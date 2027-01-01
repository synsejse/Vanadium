package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.tracking.MotionPublisher;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * The turns of one boat and everybody in it: one per slot, and only the newest if it missed some. Each works out the
 * next {@link VehicleTree} in private and publishes it if the tree, the terrain and the clock's policy are still what
 * it began with. It asks for its next turn itself and never for the server thread.
 */
final class VehicleTurn implements Turn {
    /** Before it tries again after somebody else's change. */
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final VehicleSimulation simulation;
    private final UUID boat;
    private final Slot<VehicleTree> tree;
    private final Slot<VehicleInput> input;
    private final MotionPublisher motion;

    /** The tree's. A later one at the same key belongs to another turn. */
    private final long life;

    VehicleTurn(VehicleSimulation simulation, UUID boat, Slot<VehicleTree> tree, Slot<VehicleInput> input, long life,
                MotionPublisher motion) {
        this.simulation = simulation;
        this.boat = boat;
        this.tree = tree;
        this.input = input;
        this.life = life;
        this.motion = motion;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        VehicleSimulation.Worker own = this.simulation.worker(worker);
        Plan plan = own.plan();
        plan.clear();
        try {
            this.advance(handle, own, plan);
        } finally {
            // Otherwise it keeps the terrain alive that it read.
            plan.clear();
        }
    }

    private void advance(TurnHandle handle, VehicleSimulation.Worker worker, Plan plan) {
        Image<VehicleTree> image = plan.require(this.tree);
        VehicleTree current = image.value();
        VehicleInput input = this.input.observe().value();
        if (current == null || input == null || image.life() != this.life || current.handedBack()) {
            return;
        }
        if (!this.simulation.requireRunning(plan)) {
            return;
        }

        long slot = this.simulation.clock().slot();
        if (slot <= current.lastTurn()) {
            handle.scheduleSlot(this.simulation.clock(), current.lastTurn() + 1);
            return;
        }

        VehicleTree next = worker.motion().advance(current, input, this.simulation.terrain(plan, handle), slot);
        if (next == null) {
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
            return;
        }
        plan.update(image, next);
        VehicleGate gate = this.simulation.gate();
        gate.drafted(this.boat, current.pose().position(), next.pose().position());

        if (worker.publisher().publish(plan) == PublishResult.RETRY) {
            handle.schedule(System.nanoTime() + RETRY_NANOS);
        } else if (!next.handedBack()) {
            gate.published(this.boat);
            BoatPose pose = next.pose();
            this.motion.publish(pose.position(), pose.yRot(), pose.xRot(), pose.onGround());
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
        }
    }

    /** The published state, or null if this boat has no turns of its own any more. Any thread. */
    @Nullable VehicleTree tree() {
        Image<VehicleTree> image = this.tree.observe();
        return image.life() == this.life ? image.value() : null;
    }

    UUID uuid() {
        return this.boat;
    }

    Slot<VehicleTree> treeSlot() {
        return this.tree;
    }

    Slot<VehicleInput> inputSlot() {
        return this.input;
    }

    long life() {
        return this.life;
    }

    @Override
    public String toString() {
        return "boat " + this.boat;
    }
}
