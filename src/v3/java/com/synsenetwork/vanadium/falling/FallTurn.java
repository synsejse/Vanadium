package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * The turns of one falling block: one per slot, and only the newest if it missed some. Each works out the next
 * {@link FallState} in private and publishes it if the block, the terrain and the clock's policy are still what it
 * began with. It asks for its next turn itself and never for the server thread. After a state that is handed back it
 * asks for no other.
 */
final class FallTurn implements Turn {
    /** Before it tries again after somebody else's change. */
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final FallSimulation simulation;
    private final UUID block;
    private final Slot<FallState> state;

    /** The state's. A later one at the same key belongs to another turn. */
    private final long life;

    /** Written by the server thread. Not part of a plan, so neither side makes the other try again. */
    private volatile DropRange range;

    FallTurn(FallSimulation simulation, UUID block, Slot<FallState> state, long life, DropRange range) {
        this.simulation = simulation;
        this.block = block;
        this.state = state;
        this.life = life;
        this.range = range;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        FallSimulation.Worker own = this.simulation.worker(worker);
        Plan plan = own.plan();
        plan.clear();
        try {
            this.advance(handle, own, plan);
        } finally {
            // Otherwise it keeps the terrain alive that it read.
            plan.clear();
        }
    }

    private void advance(TurnHandle handle, FallSimulation.Worker worker, Plan plan) {
        Image<FallState> image = plan.require(this.state);
        FallState current = image.value();
        if (current == null || image.life() != this.life || current.handedBack()) {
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

        FallState next = worker.motion().advance(current, this.range, this.simulation.blocks(),
                this.simulation.terrain(plan, handle), slot);
        if (next == null) {
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
            return;
        }
        plan.update(image, next);
        this.simulation.gate().drafted(this.block, current.pose().position(), next.pose().position());

        if (worker.publisher().publish(plan) == PublishResult.RETRY) {
            handle.schedule(System.nanoTime() + RETRY_NANOS);
        } else if (!next.handedBack()) {
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
        }
    }

    /** The published state, or null if this block has no turns of its own any more. Any thread. */
    @Nullable FallState state() {
        Image<FallState> image = this.state.observe();
        return image.life() == this.life ? image.value() : null;
    }

    DropRange range() {
        return this.range;
    }

    /** Server thread, which has seen that nothing solid is there. */
    void setRange(DropRange range) {
        this.range = range;
    }

    Slot<FallState> stateSlot() {
        return this.state;
    }

    long life() {
        return this.life;
    }

    @Override
    public String toString() {
        return "falling block " + this.block;
    }
}
