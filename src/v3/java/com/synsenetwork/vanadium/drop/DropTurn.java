package com.synsenetwork.vanadium.drop;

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
 * The turns of one item: one per slot, and only the newest if it missed some. Each works out the next {@link DropState}
 * in private and publishes it if the item, the terrain and the clock's policy are still what it began with. It asks for
 * its next turn itself and never for the server thread.
 */
final class DropTurn implements Turn {
    /** Before it tries again after somebody else's change. */
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final DropSimulation simulation;
    private final UUID drop;
    private final Slot<DropState> state;
    private final Slot<DropRange> range;

    /** The state's. A later one at the same key belongs to another turn. */
    private final long life;

    DropTurn(DropSimulation simulation, UUID drop, Slot<DropState> state, Slot<DropRange> range, long life) {
        this.simulation = simulation;
        this.drop = drop;
        this.state = state;
        this.range = range;
        this.life = life;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        DropSimulation.Worker own = this.simulation.worker(worker);
        Plan plan = own.plan();
        plan.clear();
        try {
            this.advance(handle, own, plan);
        } finally {
            // Otherwise it keeps the terrain alive that it read.
            plan.clear();
        }
    }

    private void advance(TurnHandle handle, DropSimulation.Worker worker, Plan plan) {
        Image<DropState> image = plan.require(this.state);
        DropState current = image.value();
        DropRange range = this.range.observe().value();
        if (current == null || range == null || image.life() != this.life || current.isOver()) {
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

        DropState next = worker.motion().advance(current, range, this.simulation.blocks(),
                this.simulation.terrain(plan, handle), slot);
        if (next == null) {
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
            return;
        }
        plan.update(image, next);
        this.simulation.gate().drafted(this.drop, current.pose().position(), next.pose().position());

        if (worker.publisher().publish(plan) == PublishResult.RETRY) {
            handle.schedule(System.nanoTime() + RETRY_NANOS);
        } else if (!next.isOver()) {
            handle.scheduleSlot(this.simulation.clock(), slot + 1);
        }
    }

    /** The published state, or null if this item has no turns of its own any more. Any thread. */
    @Nullable DropState state() {
        Image<DropState> image = this.state.observe();
        return image.life() == this.life ? image.value() : null;
    }

    UUID uuid() {
        return this.drop;
    }

    Slot<DropState> stateSlot() {
        return this.state;
    }

    Slot<DropRange> rangeSlot() {
        return this.range;
    }

    long life() {
        return this.life;
    }

    @Override
    public String toString() {
        return "item " + this.drop;
    }
}
