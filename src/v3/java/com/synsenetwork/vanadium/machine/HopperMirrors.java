package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.Container;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongFunction;
import java.util.function.Predicate;

/**
 * Exchanges one level's live containers with the images that its hoppers' turns work on. Knows no level, so that tests
 * need none. Server thread, which never waits here: what can't be published is tried again in the next tick.
 *
 * <p>Only the server thread begins the life of a container's image, always with what the live container has. A transfer
 * makes the next revision of it, which other transfers can start from before the server thread has seen it. Transfers
 * are installed in the order of the revisions, each in all its live containers or in none, and only if these still are
 * the ones that were captured, with the items that the transfers before left there. If not, it is refused, with
 * everything that started from it.
 *
 * <p>One hopper's tick takes at most {@link #MAX_STEPS} steps through these transfers, and the next ticks go on. A
 * transfer that nothing comes before is always its own hopper's first step, so even the longest network gets on in
 * every tick.
 */
final class HopperMirrors {
    /** A worker that is about to fail, or a save cut, can come between. */
    private static final int MAX_ATTEMPTS = 16;

    /**
     * How often one {@link #exchange} goes back to another hopper, or installs or refuses a transfer. Enough for all
     * {@link CompletedTransfers#MAX} of its own hopper and as many steps for others. Chosen, not measured.
     */
    static final int MAX_STEPS = 2 * CompletedTransfers.MAX;

    private final int dimension;
    private final Slots slots;
    private final Publisher publisher;
    private final Plan plan;
    private final TurnPool turns;
    private final HopperWorkers workers;
    private final ItemIdentities identities = new ItemIdentities();

    /** By packed block position. */
    private final Long2ObjectOpenHashMap<MirroredHopper> hoppers = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<MirroredContainer> containers = new Long2ObjectOpenHashMap<>();

    /** Containers in {@link #containers} that had no user when they were added. */
    private final Set<MirroredContainer> unused = new HashSet<>();

    /** Empty between two calls of {@link #sweep}. */
    private final List<MirroredHopper> leaving = new ArrayList<>();

    /** What a hopper moves items between at the moment, by its packed block position; null if vanilla has to do it. */
    private final LongFunction<@Nullable HopperRoute> routes;

    /** Numbers the calls of {@link #exchange}. The next three are empty between two of them. */
    private long exchanges;
    /** Hoppers whose live containers were looked up. */
    private final List<MirroredHopper> followed = new ArrayList<>();
    /** The hopper that ticks, and after each hopper the one whose transfer has to come first. */
    private final List<MirroredHopper> installing = new ArrayList<>();
    /** Containers with something new, in the order in which they got it. */
    private final Set<MirroredContainer> changed = new LinkedHashSet<>();

    private final LongAdder installed = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private final LongAdder paused = new LongAdder();

    HopperMirrors(int dimension, Publications publications, Publisher publisher, TurnPool turns, TurnClock clock,
                  Predicate<Plan> running, LongFunction<@Nullable HopperRoute> routes) {
        this.dimension = dimension;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.plan = publications.newPlan();
        this.turns = turns;
        this.routes = routes;

        List<Plan> plans = new ArrayList<>();
        for (int i = 0; i < turns.workerCount(); i++) {
            plans.add(publications.newPlan());
        }
        this.workers = new HopperWorkers(publications, List.copyOf(plans), clock, running, new LongAdder());
    }

    /** Any thread. */
    long completedTransfers() {
        return this.workers.completed().sum();
    }

    /** Any thread. */
    long installedTransfers() {
        return this.installed.sum();
    }

    /** Any thread. */
    long refusedTransfers() {
        return this.refused.sum();
    }

    /** How often the server thread found a hopper with no room for another transfer. Any thread. */
    long pausedHoppers() {
        return this.paused.sum();
    }

    @Nullable MirroredHopper find(long position) {
        return this.hoppers.get(position);
    }

    /** Gives a hopper turns, which begin with the first {@link #exchange}. Null if there is no room for it. */
    @Nullable MirroredHopper admit(HopperRoute route) {
        long position = route.hopperPosition();
        MirroredContainer hopper = this.container(position, route.hopper());
        MirroredContainer destination = this.container(route.destinationPosition(), route.destination());
        MirroredContainer source =
                route.source() == null ? null : this.container(route.sourcePosition(), route.source());
        HopperTurn turn = new HopperTurn(this.workers, hopper.shared, destination.shared,
                source == null ? null : source.shared);

        // Hoppers of one chunk, which fill each other, share a worker while it has time.
        long chunk = ChunkPos.pack(SectionPos.blockToSectionCoord(BlockPos.getX(position)),
                SectionPos.blockToSectionCoord(BlockPos.getZ(position)));
        int home = Math.floorMod(HashCommon.mix(chunk), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            this.forgetSlots(turn);
            return null;
        }
        if (!this.create(turn.turnSlot(), turn)) {
            handle.retire();
            this.forgetSlots(turn);
            return null;
        }

        // As another hopper's destination its cooldown wasn't followed.
        hopper.invalidate();
        MirroredHopper created = new MirroredHopper(turn, handle, hopper, destination, source);
        for (MirroredContainer container : created.containers) {
            container.addUser(created);
        }
        this.hoppers.put(position, created);
        return created;
    }

    /** Of a turn that was never published, which nobody else knows. */
    private void forgetSlots(HopperTurn turn) {
        this.slots.forget(turn.turnSlot());
        this.slots.forget(turn.transferSlot());
    }

    private MirroredContainer container(long position, Container live) {
        MirroredContainer container = this.containers.get(position);
        if (container == null) {
            SlotKey<ContainerInventory> key = new SlotKey<>(this.dimension, MirroredContainer.KIND, position);
            container = new MirroredContainer(new SharedContainer(this.slots.slot(key)), live);
            this.containers.put(position, container);
            // Until the hopper is admitted, which can fail.
            this.unused.add(container);
        }
        return container;
    }

    /** Whether the hopper only counts down in this tick: its turn does nothing, and nobody has touched its cooldown. */
    boolean isCoolingDown(MirroredHopper hopper, Container live, long slot) {
        MirroredContainer own = hopper.hopper();
        return !hopper.releasing && own.live() == live && own.isCaptured() && own.hasKnownCooldown()
                && slot < own.contents().transferAt();
    }

    /** The hopper's tick as long as it {@linkplain #isCoolingDown cools down}. */
    void countDown(MirroredHopper hopper, long slot, long gameTime) {
        hopper.tickedAt = gameTime;
        MirroredContainer own = hopper.hopper();
        ((HopperAccess) own.live()).vanadium$setTickedGameTime(gameTime);
        if (own.isCaptured()) {
            own.setCooldown(own.contents().transferCooldown(slot));
        }
    }

    /**
     * The hopper's tick when it can move items: installs what its turns have moved, and tells the turns what the live
     * containers have if that is something else than they know. Other hoppers' transfers that came before in the same
     * containers are installed first, if the live world still lets those hoppers move items. What takes more than
     * {@link #MAX_STEPS} stays for the next ticks.
     *
     * @param route what was found in this tick; the hopper {@linkplain MirroredHopper#follows follows} it
     */
    void exchange(MirroredHopper hopper, HopperRoute route, long slot, long gameTime) {
        this.exchanges++;
        this.follow(hopper, route);
        boolean finished = this.installPending(hopper, slot, gameTime);
        for (MirroredHopper followed : this.followed) {
            this.forgetInstalled(followed);
        }

        // All of it before anyone hears of it.
        for (MirroredContainer container : this.changed) {
            container.live().setChanged();
        }
        this.changed.clear();

        for (MirroredHopper followed : this.followed) {
            for (MirroredContainer container : followed.containers) {
                // While transfers wait, a changed container keeps its life until the first of them that contradicts
                // it. A new life would also refuse those before that one.
                if (!container.isCaptured() || finished && !container.isUnchanged()) {
                    this.capture(container, slot, gameTime);
                }
            }
        }
        this.followed.clear();
        this.countDown(hopper, slot, gameTime);
    }

    private void follow(MirroredHopper hopper, HopperRoute route) {
        hopper.followedIn = this.exchanges;
        this.followed.add(hopper);
        MirroredContainer own = hopper.hopper();
        own.follow(route.hopper());
        hopper.containers[1].follow(route.destination());
        if (route.source() != null) {
            hopper.containers[2].follow(route.source());
        }
        if (!own.hasKnownCooldown()) {
            own.invalidate();
        }
    }

    /** {@link #follow} for a hopper that isn't ticking. False if it can't move items any more: its own tick ends it. */
    private boolean followNow(MirroredHopper hopper) {
        if (hopper.followedIn == this.exchanges) {
            return true;
        }

        HopperRoute route = hopper.releasing ? null : this.routes.apply(hopper.hopper().position());
        if (route == null || !hopper.follows(route)) {
            return false;
        }
        this.follow(hopper, route);
        return true;
    }

    /**
     * Installs or refuses the hopper's transfers, each after those it was made from. Every step goes back to an earlier
     * publication or ends a transfer, so loops of hoppers end, too: no hopper is in {@link #installing} twice. Returns
     * false if transfers stay, because there are too many for one tick or an earlier one can't be installed yet.
     */
    private boolean installPending(MirroredHopper hopper, long slot, long gameTime) {
        boolean ended = false;
        this.installing.add(hopper);
        for (int step = 0; step < MAX_STEPS && !this.installing.isEmpty(); step++) {
            MirroredHopper next = this.installing.getLast();
            CompletedTransfer transfer = next.oldestPending();
            if (transfer == null) {
                this.installing.removeLast();
                continue;
            }
            if (!isOfThisLife(next, transfer)) {
                this.refuse(next);
                ended = true;
                this.installing.removeLast();
                continue;
            }

            MirroredContainer behind = findBehind(next, transfer);
            if (behind != null) {
                MirroredHopper earlier = findNextChanger(behind);
                if (earlier == null || earlier.heldBackAt == gameTime || !this.followNow(earlier)) {
                    // The transfers stay until that hopper has ticked or is released.
                    break;
                }
                this.installing.add(earlier);
                continue;
            }

            if (isUnchanged(next, transfer)) {
                this.install(next, transfer, slot, gameTime);
            } else {
                this.refuse(next);
            }
            ended = true;
            // The one that waits for this may be able to go on.
            if (next != hopper) {
                this.installing.removeLast();
            }
        }

        boolean finished = this.installing.isEmpty();
        if (!finished && !ended) {
            // Or each hopper of a long network would go back the same way in this tick, for nothing.
            for (MirroredHopper waiting : this.installing) {
                waiting.heldBackAt = gameTime;
            }
        }
        this.installing.clear();
        return finished;
    }

    private static boolean isOfThisLife(MirroredHopper hopper, CompletedTransfer transfer) {
        for (int i = 0; i < hopper.containers.length; i++) {
            CompletedTransfer.Change change = transfer.change(i);
            if (change != null && change.life() != hopper.containers[i].life()) {
                return false;
            }
        }
        return true;
    }

    /** A container in which another transfer comes before this one, or null. */
    private static @Nullable MirroredContainer findBehind(MirroredHopper hopper, CompletedTransfer transfer) {
        for (int i = 0; i < hopper.containers.length; i++) {
            CompletedTransfer.Change change = transfer.change(i);
            if (change != null && change.revision() != hopper.containers[i].revision()) {
                return hopper.containers[i];
            }
        }
        return null;
    }

    private static @Nullable MirroredHopper findNextChanger(MirroredContainer container) {
        for (MirroredHopper user : container.users()) {
            if (user.changesNext(container)) {
                return user;
            }
        }
        return null;
    }

    private static boolean isUnchanged(MirroredHopper hopper, CompletedTransfer transfer) {
        for (int i = 0; i < hopper.containers.length; i++) {
            if (transfer.change(i) != null && !hopper.containers[i].isUnchanged()) {
                return false;
            }
        }
        return true;
    }

    private void install(MirroredHopper hopper, CompletedTransfer transfer, long slot, long gameTime) {
        for (int i = 0; i < hopper.containers.length; i++) {
            CompletedTransfer.Change change = transfer.change(i);
            if (change == null) {
                continue;
            }

            MirroredContainer container = hopper.containers[i];
            long transferAt = container.contents().transferAt();
            container.install(change.after());
            if (change.after().transferAt() != transferAt) {
                setCooldown(container, slot, gameTime);
            }
            this.changed.add(container);
        }
        hopper.installed = transfer;
        this.installed.increment();
    }

    /**
     * Makes room for the hopper's next transfers. If that fails, {@link MirroredHopper#installed} still tells which
     * ones are in the live containers, and the next exchange tries again.
     */
    private void forgetInstalled(MirroredHopper hopper) {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            this.plan.clear();
            Image<CompletedTransfers> image = this.plan.require(hopper.turn.transferSlot());
            CompletedTransfers transfers = image.value();
            int installed = transfers == null ? 0 : transfers.indexAfter(hopper.installed);
            if (installed == 0) {
                this.plan.clear();
                return;
            }

            if (installed == transfers.size()) {
                this.plan.retire(image);
            } else {
                this.plan.update(image, transfers.from(installed));
            }
            if (this.publish()) {
                hopper.installed = null;
                this.resume(hopper, transfers);
                return;
            }
        }
    }

    /** Lets the hopper go on if it had no room for another transfer. */
    private void resume(MirroredHopper hopper, CompletedTransfers before) {
        if (before.isFull()) {
            this.paused.increment();
            hopper.handle.signal();
        }
    }

    /**
     * Forgets all transfers that aren't installed: each one started from what the one before it left in the hopper.
     * Transfers of other hoppers that started from these find that their containers' lives are over.
     */
    private void refuse(MirroredHopper hopper) {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            this.plan.clear();
            Image<CompletedTransfers> image = this.plan.require(hopper.turn.transferSlot());
            CompletedTransfers transfers = image.value();
            if (transfers == null) {
                this.plan.clear();
                return;
            }

            // Also if it can't be published: the containers are wrong without these transfers.
            int count = invalidatePending(hopper, transfers);
            this.plan.retire(image);
            if (this.publish()) {
                this.refused.add(count);
                hopper.installed = null;
                this.resume(hopper, transfers);
                return;
            }
        }
    }

    /** Has the containers of all transfers that aren't installed captured again. Returns how many those are. */
    private static int invalidatePending(MirroredHopper hopper, CompletedTransfers transfers) {
        int first = transfers.indexAfter(hopper.installed);
        for (int i = first; i < transfers.size(); i++) {
            for (int j = 0; j < hopper.containers.length; j++) {
                CompletedTransfer.Change change = transfers.get(i).change(j);
                if (change != null && change.life() == hopper.containers[j].life()) {
                    hopper.containers[j].invalidate();
                }
            }
        }
        return transfers.size() - first;
    }

    private void capture(MirroredContainer container, long slot, long gameTime) {
        long transferAt = ContainerInventory.NO_HOPPER;
        if (container.live() instanceof HopperAccess hopper) {
            int ticks = hopper.vanadium$cooldown() - ticksToCome(hopper, gameTime);
            transferAt = slot + Math.max(0, ticks);
        }

        ContainerInventory contents =
                new ContainerInventory(HeldSlots.of(container.live(), this.identities), transferAt);
        if (this.create(container.shared.slot, contents)) {
            // A turn may have changed it already, but the life is the same.
            container.captured(contents, container.shared.slot.observe().life());
            container.shared.signal();
        }
    }

    /** Vanilla's cooldown counts the hopper's tick in this game tick, too, if that is still to come. */
    private static int ticksToCome(HopperAccess hopper, long gameTime) {
        return hopper.vanadium$tickedGameTime() == gameTime ? 0 : 1;
    }

    private static void setCooldown(MirroredContainer container, long slot, long gameTime) {
        container.setCooldown(container.contents().transferCooldown(slot)
                + ticksToCome((HopperAccess) container.live(), gameTime));
    }

    /**
     * Ends a hopper's turns and gives it back to vanilla. What they moved without its being installed never happened.
     * Returns false if what they published is still there, and {@link #sweep} has to go on.
     */
    boolean release(MirroredHopper hopper, long slot, long gameTime) {
        MirroredContainer own = hopper.hopper();
        if (!hopper.releasing) {
            hopper.releasing = true;
            hopper.handle.retire();
            if (own.isCaptured() && own.contents().isHopper() && own.hasKnownCooldown()) {
                setCooldown(own, slot, gameTime);
            }
        }

        if (hopper.turn.turnSlot().observe().isPresent() && !this.retireTurn(hopper)) {
            return false;
        }
        // A last turn that planned before that can still have its claim here, only to give it up.
        if (!this.slots.forget(hopper.turn.transferSlot())) {
            return false;
        }

        this.slots.forget(hopper.turn.turnSlot());
        this.hoppers.remove(own.position());
        for (MirroredContainer container : hopper.containers) {
            container.removeUser(hopper);
            if (container.users().isEmpty()) {
                this.unused.add(container);
            }
        }
        return true;
    }

    /** Takes back what the hopper's turns have published. Returns false if that has to wait. */
    private boolean retireTurn(MirroredHopper hopper) {
        int refused;
        int attempt = 0;
        do {
            if (attempt++ == MAX_ATTEMPTS) {
                return false;
            }

            // Together: a last turn that still runs can't complete a transfer that nobody would look at.
            this.plan.clear();
            this.plan.retire(this.plan.require(hopper.turn.turnSlot()));
            Image<CompletedTransfers> image = this.plan.require(hopper.turn.transferSlot());
            CompletedTransfers transfers = image.value();
            refused = 0;
            if (transfers != null) {
                refused = invalidatePending(hopper, transfers);
                this.plan.retire(image);
            }
        } while (!this.publish());

        this.refused.add(refused);
        return true;
    }

    /** Releases the hoppers that use the container at a packed block position. */
    void releaseUsers(long position, long slot, long gameTime) {
        MirroredContainer container = this.containers.get(position);
        if (container != null) {
            for (MirroredHopper hopper : List.copyOf(container.users())) {
                this.release(hopper, slot, gameTime);
            }
        }
    }

    /** After the level's hoppers have ticked: releases those that haven't, and drops what nobody uses. */
    void sweep(long slot, long gameTime) {
        for (MirroredHopper hopper : this.hoppers.values()) {
            if (hopper.releasing || hopper.tickedAt != gameTime) {
                this.leaving.add(hopper);
            }
        }
        for (MirroredHopper hopper : this.leaving) {
            this.release(hopper, slot, gameTime);
        }
        this.leaving.clear();

        this.unused.removeIf(container -> !container.users().isEmpty() || this.retire(container));
    }

    private boolean retire(MirroredContainer container) {
        if (container.shared.slot.observe().isPresent()) {
            this.plan.clear();
            this.plan.retire(this.plan.require(container.shared.slot));
            if (!this.publish()) {
                return false;
            }
        }

        this.slots.forget(container.shared.slot);
        this.containers.remove(container.position());
        return true;
    }

    /** Ends all turns without publishing anything: the published state goes with the server. */
    void close() {
        for (MirroredHopper hopper : this.hoppers.values()) {
            hopper.handle.retire();
        }
        this.hoppers.clear();
        this.containers.clear();
        this.unused.clear();
    }

    /** Begins a life at the slot, in place of what is there. Returns false if that has to wait. */
    private <T> boolean create(Slot<T> slot, T value) {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            this.plan.clear();
            this.plan.create(this.plan.require(slot), value);
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        // Lets go of the images.
        this.plan.clear();
        return applied;
    }
}
