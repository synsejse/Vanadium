package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.inventory.DroppedStack;
import com.synsenetwork.vanadium.inventory.PickupInput;
import com.synsenetwork.vanadium.inventory.PickupReceipts;
import com.synsenetwork.vanadium.inventory.PlayerInventory;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;

/**
 * The published players and drops of one level's pickups, and the order in which the live ones get the results. Knows
 * nothing of a live world, so that tests need none. Host, except {@link #progress}.
 *
 * <p>The host only writes what no open request can change: an inventory while its player has none open, a drop before
 * the first and after the last that names it, and bodies, which turns merely read. So it never competes with a turn.
 */
final class PublishedPickups implements AutoCloseable {
    /** Only a save cut that begins meanwhile makes the host plan again, and cuts come one at a time. */
    private static final int MAX_ATTEMPTS = 16;
    /** The live item is authoritative. A tentative pickup can still be discarded. */
    private static final Kind<DroppedStack> STACK = Kind.inMemory(213, "pickup stack");

    private final int dimension;
    private final Publications publications;
    private final Slots slots;
    private final Publisher publisher;
    private final TurnPool turns;
    private final Plan plan;

    /** Those who have joined, until their last request is finished. */
    private final Map<UUID, PlayerPickups> players = new HashMap<>();

    /** Those with open requests. */
    private final Set<PlayerPickups> busy = new LinkedHashSet<>();

    private final Map<UUID, PublishedDrop> drops = new HashMap<>();

    /** From all turns to the host. */
    private final Queue<PickupRequest> settledRequests = new ConcurrentLinkedQueue<>();

    private final LongAdder submitted = new LongAdder();
    private final LongAdder settled = new LongAdder();
    private final LongAdder retried = new LongAdder();
    private final LongAdder projected = new LongAdder();
    private final LongAdder discarded = new LongAdder();

    PublishedPickups(int dimension, Publications publications, Publisher publisher, TurnPool turns) {
        this.dimension = dimension;
        this.publications = publications;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.turns = turns;
        this.plan = publications.newPlan();
    }

    /**
     * Gives a player turns. Null if the pool has no room, or as long as requests of an earlier life are open.
     */
    @Nullable PlayerPickups join(UUID id, PickerBody body, PlayerInventory inventory) {
        if (this.players.containsKey(id)) {
            return null;
        }
        PlayerPickups player = new PlayerPickups(id, this.dimension, this.publications, this.settledRequests,
                this.settled, this.retried);
        int home = Math.floorMod(id.hashCode(), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.PLAYER, home, player);
        if (handle == null) {
            return null;
        }

        int attempt = 0;
        do {
            this.plan.clear();
            this.plan.create(this.plan.require(this.slots.slot(player.bodyKey)), body);
            this.plan.create(this.plan.require(this.slots.slot(player.inventoryKey)), inventory);
        } while (this.mustRetry(++attempt));
        player.begin(handle, this.slots.slot(player.bodyKey).observe().life(),
                this.slots.slot(player.inventoryKey).observe().life());
        this.players.put(id, player);
        return player;
    }

    /** What is published of a player who has joined. */
    PlayerInventory inventory(PlayerPickups player) {
        PlayerInventory inventory = this.slots.slot(player.inventoryKey).observe().value();
        if (inventory == null) {
            throw new IllegalStateException(player + " have ended");
        }
        return inventory;
    }

    /** Publishes where the player is and what they may do, if that has changed. */
    void updateBody(PlayerPickups player, PickerBody body) {
        if (!body.equals(this.slots.slot(player.bodyKey).observe().value())) {
            this.update(player.bodyKey, body);
        }
    }

    /** Publishes what the live player has, in place of what a discarded transfer may have left. */
    void replaceInventory(PlayerPickups player, PlayerInventory inventory) {
        if (!player.open.isEmpty()) {
            throw new IllegalStateException(player + " are open and may still change the inventory");
        }
        this.update(player.inventoryKey, inventory);
    }

    private <T> void update(SlotKey<T> key, T value) {
        int attempt = 0;
        do {
            this.plan.clear();
            this.plan.update(this.plan.require(this.slots.slot(key)), value);
        } while (this.mustRetry(++attempt));
    }

    /** The drop as somebody's open request has it, or null if there is none. */
    @Nullable PublishedDrop drop(UUID id) {
        return this.drops.get(id);
    }

    /** Publishes a drop that isn't. A {@link #submit} for it has to follow. */
    PublishedDrop offer(UUID id, DroppedStack stack, DropBody body) {
        if (this.drops.containsKey(id)) {
            throw new IllegalStateException("drop " + id + " is published");
        }
        SlotKey<DroppedStack> key = new SlotKey<>(this.dimension, STACK, id.getMostSignificantBits(),
                id.getLeastSignificantBits());
        int attempt = 0;
        do {
            this.plan.clear();
            this.plan.create(this.plan.require(this.slots.slot(key)), stack);
            this.plan.create(this.plan.require(this.slots.slot(DropBody.key(this.dimension, id))), body);
        } while (this.mustRetry(++attempt));

        PublishedDrop drop = new PublishedDrop(id, key, this.slots.slot(key).observe().life());
        this.drops.put(id, drop);
        return drop;
    }

    /** @param player one who need not {@linkplain PlayerPickups#mustWaitFor wait} */
    void submit(PlayerPickups player, PublishedDrop drop, long gameTime, PickupProjection projection) {
        PickupInput input = new PickupInput(player.bodyLife, player.bodyLife, player.inventoryKey,
                player.inventoryLife, ++player.lastSequence, drop.key, drop.life);
        PickupRequest request = new PickupRequest(drop, input, gameTime, projection);
        player.open.add(request);
        drop.open++;
        this.busy.add(player);
        this.submitted.increment();
        player.submit(request);
    }

    /**
     * Finishes what the turns have settled, in an order in which it was published: a player's transfers in that of
     * their touches, a drop's in that of its revisions. Waits for nothing; what isn't due is left for the next call.
     */
    void settle() {
        PickupRequest request;
        while ((request = this.settledRequests.poll()) != null) {
            request.settled = true;
        }

        boolean progressed;
        do {
            progressed = false;
            for (PlayerPickups player : List.copyOf(this.busy)) {
                progressed |= this.finishDue(player);
            }
        } while (progressed);
    }

    private boolean finishDue(PlayerPickups player) {
        boolean progressed = false;
        PickupRequest request;
        while ((request = player.open.peek()) != null && request.isDue()) {
            player.open.remove();
            this.finish(player, request);
            progressed = true;
        }

        if (player.open.isEmpty()) {
            this.busy.remove(player);
            player.broken = false;
            if (player.gone) {
                this.end(player);
            }
        }
        return progressed;
    }

    private void finish(PlayerPickups player, PickupRequest request) {
        PublishedDrop drop = request.drop;
        if (request.transfer != null) {
            if (!player.gone && !player.broken && !drop.broken && request.projection.project(request.transfer)) {
                drop.revision++;
                this.projected.increment();
            } else {
                // Whatever was published on top of it is wrong, too. The live ones stay as they are, and a later
                // touch begins with them again.
                player.broken = true;
                drop.broken = true;
                this.discarded.increment();
            }
        }

        drop.open--;
        if (drop.open == 0) {
            this.drops.remove(drop.id);
            this.retire(drop.key, DropBody.key(this.dimension, drop.id));
        }
    }

    /**
     * Ends the life of a player who left the level. Requests that no turn has settled take nothing any more, and what
     * is settled is discarded. Calling it again does nothing.
     */
    void leave(PlayerPickups player) {
        if (player.gone) {
            return;
        }
        player.gone = true;
        this.retire(player.bodyKey);
        if (!this.busy.contains(player)) {
            this.end(player);
        }
    }

    private void end(PlayerPickups player) {
        player.endTurns();
        // A request settling after leave may have looked up the absent body again.
        this.retire(player.bodyKey, player.inventoryKey, PickupReceipts.key(this.dimension, player.bodyLife));
        this.players.remove(player.id, player);
    }

    /**
     * Ends all players' lives. A turn that still runs publishes no transfer after this, and nothing is projected any
     * more. What open requests name stays published, as it does in the server's other slots. Calling it again does
     * nothing.
     */
    @Override
    public void close() {
        for (PlayerPickups player : List.copyOf(this.players.values())) {
            this.leave(player);
            player.endTurns();
        }
        this.players.clear();
        this.busy.clear();
        this.drops.clear();
        this.settledRequests.clear();
    }

    /** Any thread. */
    PickupProgress progress() {
        return new PickupProgress(this.submitted.sum(), this.settled.sum(), this.retried.sum(), this.projected.sum(),
                this.discarded.sum());
    }

    /** Leaves nothing at the keys, and drops their slots. */
    private void retire(SlotKey<?>... keys) {
        int attempt = 0;
        do {
            this.plan.clear();
            for (SlotKey<?> key : keys) {
                Image<?> image = this.plan.require(this.slots.slot(key));
                if (image.isPresent()) {
                    this.plan.retire(image);
                }
            }
        } while (this.mustRetry(++attempt));
        for (SlotKey<?> key : keys) {
            this.slots.forget(this.slots.slot(key));
        }
    }

    /** Publishes the plan. True if nothing happened and it has to be made again. */
    private boolean mustRetry(int attempt) {
        if (this.publisher.publish(this.plan) == PublishResult.APPLIED) {
            // Lets go of the images.
            this.plan.clear();
            return false;
        }
        if (attempt == MAX_ATTEMPTS) {
            throw new IllegalStateException("a pickup could not be published in " + MAX_ATTEMPTS + " attempts");
        }
        return true;
    }
}
