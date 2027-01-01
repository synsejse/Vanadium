package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.inventory.DropTouch;
import com.synsenetwork.vanadium.inventory.DroppedStack;
import com.synsenetwork.vanadium.inventory.Pickup;
import com.synsenetwork.vanadium.inventory.PickupPlayer;
import com.synsenetwork.vanadium.inventory.PickupReceipt;
import com.synsenetwork.vanadium.inventory.PickupReceipts;
import com.synsenetwork.vanadium.inventory.PlayerInventory;
import com.synsenetwork.vanadium.inventory.StagedPickup;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;

/**
 * One player's pickups in one level. A turn settles the requests in the order of the touches, each with a plan of its
 * own, from published state alone. {@link PublishedPickups} gives it requests and finishes what comes back.
 */
final class PlayerPickups implements Turn {
    /** Until projection, only vanilla's inventory belongs in a save. */
    private static final Kind<PlayerInventory> INVENTORY = Kind.inMemory(212, "pickup inventory");

    final UUID id;
    final int dimension;
    final SlotKey<PickerBody> bodyKey;
    final SlotKey<PlayerInventory> inventoryKey;

    private final Publications publications;
    private final Queue<PickupRequest> settledRequests;
    private final LongAdder settled;
    private final LongAdder retried;

    /** The turn's. */
    private final Plan plan;

    /** From the host to the turn, at most {@link PickupReceipts#RETAINED}. */
    private final Queue<PickupRequest> inbox = new ConcurrentLinkedQueue<>();

    /** The rest is the host's. */
    private @Nullable TurnHandle handle;
    long bodyLife;
    long inventoryLife;
    long lastSequence;

    /** What was submitted and isn't finished, oldest first. */
    final ArrayDeque<PickupRequest> open = new ArrayDeque<>();

    /** A transfer was discarded, so those that are open began from an inventory that the player never had. */
    boolean broken;

    /** The player has left the level. */
    boolean gone;

    /**
     * @param settledRequests where the turn puts what it is done with
     * @param settled         counts those
     * @param retried         counts attempts that failed
     */
    PlayerPickups(UUID id, int dimension, Publications publications, Queue<PickupRequest> settledRequests,
                  LongAdder settled, LongAdder retried) {
        this.id = id;
        this.dimension = dimension;
        this.bodyKey = PickerBody.key(dimension, id);
        this.inventoryKey = new SlotKey<>(dimension, INVENTORY,
                id.getMostSignificantBits(), id.getLeastSignificantBits());
        this.publications = publications;
        this.settledRequests = settledRequests;
        this.settled = settled;
        this.retried = retried;
        this.plan = publications.newPlan();
    }

    /** Host, once, before the first request. */
    void begin(TurnHandle handle, long bodyLife, long inventoryLife) {
        this.handle = handle;
        this.bodyLife = bodyLife;
        this.inventoryLife = inventoryLife;
    }

    /** Host. */
    void submit(PickupRequest request) {
        this.inbox.add(request);
        Objects.requireNonNull(this.handle).signal();
    }

    /** Host. No turn begins after this. */
    void endTurns() {
        Objects.requireNonNull(this.handle).retire();
    }

    /** Host. Whether another touch of the drop has to wait: for this one, or for room. */
    boolean mustWaitFor(UUID drop) {
        if (this.open.size() == PickupReceipts.RETAINED) {
            return true;
        }
        for (PickupRequest request : this.open) {
            if (request.drop.id.equals(drop)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        PickupRequest request = this.inbox.peek();
        while (request != null) {
            if (!this.settle(request, worker)) {
                this.retried.increment();
                handle.signal();
                return;
            }

            this.inbox.remove();
            this.settledRequests.add(request);
            this.settled.increment();
            request = this.inbox.peek();
        }
    }

    /** One attempt. False if nothing was published. */
    private boolean settle(PickupRequest request, int worker) {
        Plan plan = this.plan;
        plan.clear();
        Slots slots = this.publications.slots();
        Image<PickerBody> bodyImage = plan.require(slots.slot(this.bodyKey));
        Image<DropBody> dropBodyImage = plan.require(slots.slot(DropBody.key(this.dimension, request.drop.id)));
        PickerBody body = bodyImage.value();
        DropBody dropBody = dropBodyImage.value();

        PickupPlayer player = new PickupPlayer(this.id, bodyImage, bodyImage,
                body != null && body.canPickUp(), body != null && body.infiniteMaterials());
        DropTouch touch = body == null || dropBody == null ? null
                : new DropTouch(dropBodyImage, dropBody.box(), body.reach());
        StagedPickup staged = Pickup.stage(slots, plan, request.input, player, touch, request.gameTime);
        if (staged.state() == StagedPickup.State.EARLY || staged.state() == StagedPickup.State.REPEATED) {
            throw new IllegalStateException("pickup " + request.input.sequence() + " of " + this.id
                    + " came out of order: " + staged.state());
        }
        if (staged.removesDrop()) {
            plan.retire(dropBodyImage);
        }

        // Before publishing, which closes the plan. Nobody gets it unless that succeeds.
        PickupTransfer transfer = null;
        PickupReceipt receipt = staged.receipt();
        if (receipt != null && receipt.moved() != null) {
            Image<PlayerInventory> inventory = plan.require(slots.slot(this.inventoryKey));
            Image<DroppedStack> drop = plan.require(slots.slot(request.input.drop()));
            transfer = new PickupTransfer(receipt, Objects.requireNonNull(body),
                    Objects.requireNonNull(inventory.value()), Objects.requireNonNull(plan.draft(inventory)),
                    Objects.requireNonNull(drop.value()), drop.revision());
        }
        PublishResult result = this.publications.publisher(worker).publish(plan);
        plan.clear();
        if (result == PublishResult.RETRY) {
            return false;
        }

        request.transfer = transfer;
        return true;
    }

    @Override
    public String toString() {
        return "pickups of " + this.id;
    }
}
