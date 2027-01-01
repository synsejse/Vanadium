package com.synsenetwork.vanadium.turn;

import org.jspecify.annotations.Nullable;

/** What the live fixtures ask about the calling thread. In this package, because the release hides its workers. */
public final class WorkerTurns {
    private WorkerTurns() {
    }

    /** Whether the calling thread is a worker of any {@link TurnPool}. Cheap enough for each look at a chunk. */
    public static boolean isWorker() {
        return Thread.currentThread() instanceof TurnWorker;
    }

    /** The turn that the calling worker runs, or null if it runs none or the thread is no worker. */
    public static TurnPool.@Nullable RunningTurn current() {
        return Thread.currentThread() instanceof TurnWorker worker ? worker.runningTurn() : null;
    }
}
