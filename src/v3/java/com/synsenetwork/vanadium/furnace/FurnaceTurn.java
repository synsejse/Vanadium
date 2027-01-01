package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

/**
 * The owner that works one furnace, on any worker. It sleeps from one {@linkplain FurnaceState#eventAt event} to the
 * next, and publishes each in the furnace's slot without waiting for the server thread to install the one before. Its
 * slot is its own: once the server thread has let go of the furnace, nothing is in there, and a late turn ends.
 */
final class FurnaceTurn implements Turn {
    /** Vanilla saves the live furnace, so no save cut may have its copy. */
    static final Kind<FurnaceState> KIND = Kind.inMemory(310, "furnace");

    /** What one turn catches up on at most. Chosen, not measured. */
    private static final int MAX_EVENTS = 64;

    private final FurnaceWorkers workers;
    private final Slot<FurnaceState> slot;

    FurnaceTurn(FurnaceWorkers workers, Slot<FurnaceState> slot) {
        this.workers = workers;
        this.slot = slot;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        Plan plan = this.workers.plans.get(worker);
        plan.clear();
        try {
            this.advance(handle, worker, plan);
        } finally {
            // Lets go of the images.
            plan.clear();
        }
    }

    private void advance(TurnHandle handle, int worker, Plan plan) {
        if (!this.workers.running.test(plan)) {
            return;
        }

        long now = this.workers.clock.slot();
        FurnaceState state = this.stage(plan, now);
        if (state == null) {
            return;
        }
        if (state != plan.require(this.slot).value()) {
            this.workers.gate.planned(this.slot.key().low());
            if (this.workers.publications.publisher(worker).publish(plan) == PublishResult.RETRY) {
                handle.signal();
                return;
            }
        }

        if (state.eventAt() <= now) {
            handle.signal();
        } else if (state.eventAt() != FurnaceState.NEVER) {
            handle.scheduleSlot(this.workers.clock, state.eventAt());
        }
    }

    /**
     * Has the plan publish what the furnace does up to a slot, if that is anything. Returns the state that the furnace
     * then has, or null if it no longer has turns.
     */
    @Nullable FurnaceState stage(Plan plan, long now) {
        Image<FurnaceState> image = plan.require(this.slot);
        FurnaceState state = image.value();
        if (state == null) {
            return null;
        }

        for (int i = 0; i < MAX_EVENTS && state.eventAt() <= now; i++) {
            state = state.next();
        }
        if (state != image.value()) {
            plan.update(image, state);
        }
        return state;
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "furnace at " + BlockPos.of(this.slot.key().low()).toShortString() + " in level "
                + this.slot.key().dimension();
    }
}
