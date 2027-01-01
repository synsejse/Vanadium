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
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * Exchanges one level's live containers with the images that its hoppers' turns work on. Knows no level, so that tests
 * need none. Server thread, which never waits here: what can't be published is tried again in the next tick.
 *
 * <p>Only the server thread begins the life of a container's image, always with what the live container has. A transfer
 * changes that image once, and then nobody else can move anything there until the transfer is installed or refused. It
 * is installed in all its live containers or in none, and only if each still is the one that was captured, with the
 * same items.
 */
final class HopperMirrors {
    /** A worker that is about to fail, or a save cut, can come between. */
    private static final int MAX_ATTEMPTS = 16;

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

    private final LongAdder installed = new LongAdder();
    private final LongAdder refused = new LongAdder();

    HopperMirrors(int dimension, Publications publications, Publisher publisher, TurnPool turns, TurnClock clock,
                  Predicate<Plan> running) {
        this.dimension = dimension;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.plan = publications.newPlan();
        this.turns = turns;

        List<Plan> plans = new ArrayList<>();
        for (int i = 0; i < turns.workerCount(); i++) {
            plans.add(publications.newPlan());
        }
        this.workers = new HopperWorkers(publications, List.copyOf(plans), clock, running);
    }

    /** Any thread. */
    long installedTransfers() {
        return this.installed.sum();
    }

    /** Any thread. */
    long refusedTransfers() {
        return this.refused.sum();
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
        HopperTurn turn = new HopperTurn(this.workers, hopper.slot, destination.slot,
                source == null ? null : source.slot);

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
            container.users.add(created);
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
            container = new MirroredContainer(this.slots.slot(key), live);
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
     * The hopper's tick when it can move items: installs what its turn has moved, and tells the turns what the live
     * containers have if that is something else than they know.
     *
     * @param route what was found in this tick; the hopper {@linkplain MirroredHopper#follows follows} it
     */
    void exchange(MirroredHopper hopper, HopperRoute route, long slot, long gameTime) {
        MirroredContainer own = hopper.hopper();
        own.follow(route.hopper());
        hopper.containers[1].follow(route.destination());
        if (route.source() != null) {
            hopper.containers[2].follow(route.source());
        }
        if (!own.hasKnownCooldown()) {
            own.invalidate();
        }

        CompletedTransfer transfer = hopper.turn.transferSlot().observe().value();
        if (transfer != null) {
            if (isInstallable(hopper, transfer)) {
                this.install(hopper, transfer, slot, gameTime);
            } else {
                this.refuse(hopper, transfer);
            }
        }

        for (MirroredContainer container : hopper.containers) {
            if (!container.isCaptured() || !this.isPending(container) && !container.isUnchanged()) {
                this.capture(container, slot, gameTime);
            }
        }
        this.countDown(hopper, slot, gameTime);
    }

    private static boolean isInstallable(MirroredHopper hopper, CompletedTransfer transfer) {
        for (int i = 0; i < hopper.containers.length; i++) {
            MirroredContainer container = hopper.containers[i];
            if (transfer.life(i) != CompletedTransfer.UNTOUCHED
                    && (transfer.life(i) != container.life() || !container.isUnchanged())) {
                return false;
            }
        }
        return true;
    }

    private void install(MirroredHopper hopper, CompletedTransfer transfer, long slot, long gameTime) {
        int count = hopper.containers.length;
        ContainerInventory[] moved = new ContainerInventory[count];
        int attempt = 0;
        do {
            if (attempt++ == MAX_ATTEMPTS) {
                return;
            }

            this.plan.clear();
            this.plan.retire(this.plan.require(hopper.turn.transferSlot()));
            for (int i = 0; i < count; i++) {
                if (transfer.life(i) != CompletedTransfer.UNTOUCHED) {
                    Image<ContainerInventory> image = this.plan.require(hopper.containers[i].slot);
                    moved[i] = Objects.requireNonNull(image.value());
                    this.plan.create(image, moved[i]);
                }
            }
        } while (!this.publish());

        // All of it before anyone hears of it.
        for (int i = 0; i < count; i++) {
            if (moved[i] != null) {
                MirroredContainer container = hopper.containers[i];
                long transferAt = container.contents().transferAt();
                container.install(moved[i], container.slot.observe().life());
                if (moved[i].transferAt() != transferAt) {
                    setCooldown(container, slot, gameTime);
                }
            }
        }
        for (int i = 0; i < count; i++) {
            if (moved[i] != null) {
                hopper.containers[i].live().setChanged();
                signalUsers(hopper.containers[i]);
            }
        }
        this.installed.increment();
    }

    /** Forgets a transfer. Its containers are captured again, by whichever of their hoppers ticks first. */
    private void refuse(MirroredHopper hopper, CompletedTransfer transfer) {
        Slot<CompletedTransfer> slot = hopper.turn.transferSlot();
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            this.plan.clear();
            this.plan.retire(this.plan.require(slot));
            if (this.publish()) {
                this.invalidateContainers(hopper, transfer);
                return;
            }
        }
    }

    private void invalidateContainers(MirroredHopper hopper, CompletedTransfer transfer) {
        for (int i = 0; i < hopper.containers.length; i++) {
            MirroredContainer container = hopper.containers[i];
            if (container.isCaptured() && container.life() == transfer.life(i)) {
                container.invalidate();
            }
        }
        this.refused.increment();
    }

    /** Whether a transfer there, of whichever hopper, waits for its installation. */
    private boolean isPending(MirroredContainer container) {
        return container.slot.observe().revision() > 0;
    }

    private void capture(MirroredContainer container, long slot, long gameTime) {
        long transferAt = ContainerInventory.NO_HOPPER;
        if (container.live() instanceof HopperAccess hopper) {
            int ticks = hopper.vanadium$cooldown() - ticksToCome(hopper, gameTime);
            transferAt = slot + Math.max(0, ticks);
        }

        ContainerInventory contents =
                new ContainerInventory(HeldSlots.of(container.live(), this.identities), transferAt);
        if (this.create(container.slot, contents)) {
            // A turn may have changed it already, but the life is the same.
            container.captured(contents, container.slot.observe().life());
            signalUsers(container);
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

    private static void signalUsers(MirroredContainer container) {
        for (MirroredHopper user : container.users) {
            user.handle.signal();
        }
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
            container.users.remove(hopper);
            if (container.users.isEmpty()) {
                this.unused.add(container);
            }
        }
        return true;
    }

    /** Takes back what the hopper's turns have published. Returns false if that has to wait. */
    private boolean retireTurn(MirroredHopper hopper) {
        CompletedTransfer transfer;
        int attempt = 0;
        do {
            if (attempt++ == MAX_ATTEMPTS) {
                return false;
            }

            // Together: a last turn that still runs can't complete a transfer that nobody would look at.
            this.plan.clear();
            this.plan.retire(this.plan.require(hopper.turn.turnSlot()));
            Image<CompletedTransfer> image = this.plan.require(hopper.turn.transferSlot());
            transfer = image.value();
            if (transfer != null) {
                this.plan.retire(image);
            }
        } while (!this.publish());

        if (transfer != null) {
            this.invalidateContainers(hopper, transfer);
        }
        return true;
    }

    /** Releases the hoppers that use the container at a packed block position. */
    void releaseUsers(long position, long slot, long gameTime) {
        MirroredContainer container = this.containers.get(position);
        if (container != null) {
            for (MirroredHopper hopper : List.copyOf(container.users)) {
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

        this.unused.removeIf(container -> !container.users.isEmpty() || this.retire(container));
    }

    private boolean retire(MirroredContainer container) {
        if (container.slot.observe().isPresent()) {
            this.plan.clear();
            this.plan.retire(this.plan.require(container.slot));
            if (!this.publish()) {
                return false;
            }
        }

        this.slots.forget(container.slot);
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
