package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

/**
 * Owns the single turn that traces one blast, on any worker. It changes nothing in the world and has no clock, so it
 * also runs while the game is frozen. {@link BlastTurns} carries the blast out.
 */
final class BlastTurn implements Turn {
    private final BlastTracer tracer;
    private final BlastOrigin origin;

    /** Null if terrain was missing. Written before {@link #done}, and by nobody after that. */
    private @Nullable BlastTargets targets;
    private volatile boolean done;

    BlastTurn(BlastTracer tracer, BlastOrigin origin) {
        this.tracer = tracer;
        this.origin = origin;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        this.targets = this.tracer.trace(this.origin, worker);
        this.done = true;
        handle.retire();
    }

    BlastOrigin origin() {
        return this.origin;
    }

    /** Any thread. */
    boolean isDone() {
        return this.done;
    }

    /** Any thread, once it {@link #isDone}. Null if terrain was missing. */
    @Nullable BlastTargets targets() {
        return this.targets;
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the rays of primed TNT at " + this.origin.x() + " " + this.origin.y() + " " + this.origin.z();
    }
}
