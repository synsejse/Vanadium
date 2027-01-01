package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

/** The blast of one TNT that waits, which {@link PendingBlasts} owns. Host. */
final class PendingBlast {
    record Trace(BlastTurn turn, TurnHandle handle) {
    }

    /** Where its next turn traces from. */
    BlastOrigin origin;

    /** Null while queued for a worker. */
    @Nullable Trace trace;

    /** The last tick in which its TNT asked. */
    long lastTick;

    /** Whether its result was there in an earlier tick that had no time left for it. */
    boolean postponed;

    PendingBlast(BlastOrigin origin) {
        this.origin = origin;
    }

    /** The turn that has traced it, or null if there is none yet. */
    @Nullable BlastTurn finishedTurn() {
        return this.trace != null && this.trace.turn.isDone() ? this.trace.turn : null;
    }
}
