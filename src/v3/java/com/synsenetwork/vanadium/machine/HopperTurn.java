package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import com.synsenetwork.vanadium.inventory.HopperTransfer;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * The owner that moves one hopper's items, on any worker, whenever the hopper's cooldown is over. It knows the
 * containers only as images. What it moves is a {@link CompletedTransfer} until the server thread has installed it in
 * the live containers. Meanwhile this hopper and the others go on from the images that it has made, until the hopper
 * has {@link CompletedTransfers#MAX} of them.
 *
 * <p>Published at {@link #turnSlot} for as long as it acts for the hopper: every plan depends on that.
 */
final class HopperTurn implements Turn {
    private static final Kind<HopperTurn> KIND = Kind.inMemory(301, "hopper turn");

    /** {@link #dueAt} of a hopper that the server thread has to do something for. It signals when it has. */
    static final long WAITING = Long.MAX_VALUE;

    private final HopperWorkers workers;

    /**
     * The very slots that it was admitted with. It never looks them up again: by the time a late turn gets on, they can
     * be forgotten, and others with other hoppers and containers be at their keys.
     */
    private final SharedContainer hopper;
    private final SharedContainer destination;
    private final @Nullable SharedContainer source;
    private final Slot<HopperTurn> turnSlot;
    private final Slot<CompletedTransfers> transferSlot;

    HopperTurn(HopperWorkers workers, SharedContainer hopper, SharedContainer destination,
               @Nullable SharedContainer source) {
        this.workers = workers;
        this.hopper = hopper;
        this.destination = destination;
        this.source = source;

        Slots slots = workers.publications().slots();
        int dimension = hopper.slot.key().dimension();
        long position = hopper.slot.key().low();
        this.turnSlot = slots.slot(new SlotKey<>(dimension, KIND, position));
        this.transferSlot = slots.slot(new SlotKey<>(dimension, CompletedTransfers.KIND, position));
    }

    Slot<HopperTurn> turnSlot() {
        return this.turnSlot;
    }

    Slot<CompletedTransfers> transferSlot() {
        return this.transferSlot;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        Plan plan = this.workers.plans().get(worker);
        plan.clear();
        try {
            this.advance(handle, worker, plan);
        } finally {
            plan.clear();
        }
    }

    private void advance(TurnHandle handle, int worker, Plan plan) {
        if (!this.workers.running().test(plan)) {
            return;
        }

        long slot = this.workers.clock().slot();
        long dueAt = this.dueAt(plan);
        if (dueAt == WAITING) {
            return;
        }
        if (slot < dueAt) {
            handle.scheduleSlot(this.workers.clock(), dueAt);
            return;
        }

        // Where nothing can move, whoever changes one of the containers signals.
        if (!this.move(plan, slot)) {
            return;
        }
        if (this.workers.publications().publisher(worker).publish(plan) == PublishResult.RETRY) {
            handle.signal();
            return;
        }

        this.workers.completed().increment();
        handle.scheduleSlot(this.workers.clock(), slot + HopperTransfer.COOLDOWN);
        this.hopper.signalOthers(handle);
        this.destination.signalOthers(handle);
        if (this.source != null) {
            this.source.signalOthers(handle);
        }
    }

    /** The slot from which the hopper can move items, or {@link #WAITING}. The plan depends on the answer. */
    long dueAt(Plan plan) {
        if (plan.require(this.turnSlot).value() != this
                || !plan.require(this.destination.slot).isPresent()
                || this.source != null && !plan.require(this.source.slot).isPresent()) {
            return WAITING;
        }
        CompletedTransfers transfers = plan.require(this.transferSlot).value();
        if (transfers != null && transfers.isFull()) {
            return WAITING;
        }

        ContainerInventory inventory = plan.require(this.hopper.slot).value();
        // A neighbour can capture a replacement container before the host sweeps away this owner.
        return inventory == null || !inventory.isHopper() ? WAITING : inventory.transferAt();
    }

    /**
     * Pushes one item and then pulls one, as vanilla does in a tick. Returns false if nothing can move.
     *
     * @param plan one in which the hopper {@linkplain #dueAt is due}
     */
    boolean move(Plan plan, long slot) {
        // Those that it is due with, whatever has become of the slots since.
        Image<ContainerInventory> hopperImage = plan.require(this.hopper.slot);
        Image<ContainerInventory> destinationImage = plan.require(this.destination.slot);
        Image<ContainerInventory> sourceImage = this.source == null ? null : plan.require(this.source.slot);
        boolean pushed = HopperTransfer.push(plan, hopperImage, destinationImage, slot)
                == HopperTransfer.Result.MOVED;
        boolean pulled = sourceImage != null
                && HopperTransfer.pull(plan, sourceImage, hopperImage, slot) == HopperTransfer.Result.MOVED;
        if (!pushed && !pulled) {
            return false;
        }

        CompletedTransfer completed = new CompletedTransfer(change(plan, hopperImage),
                pushed ? change(plan, destinationImage) : null, pulled ? change(plan, sourceImage) : null);
        Image<CompletedTransfers> transfers = plan.require(this.transferSlot);
        CompletedTransfers after = CompletedTransfers.append(transfers.value(), completed);
        if (transfers.isPresent()) {
            plan.update(transfers, after);
        } else {
            plan.create(transfers, after);
        }
        return true;
    }

    private static CompletedTransfer.Change change(Plan plan, Image<ContainerInventory> image) {
        return new CompletedTransfer.Change(image.life(), image.revision(), Objects.requireNonNull(plan.draft(image)));
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "hopper at " + BlockPos.of(this.hopper.slot.key().low()).toShortString() + " in level "
                + this.hopper.slot.key().dimension();
    }
}
