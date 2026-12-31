package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Where the calling thread stands in a {@link WorkerPool}'s wave. A wave's tasks run on the pool's workers and on the
 * thread that runs the wave, the server thread, so code that must not run beside other tasks asks here.
 */
public final class CurrentWave {
    /** Each thread's own state as a caller; read outside per-task hot paths only. */
    private static final ThreadLocal<Caller> CALLER = ThreadLocal.withInitial(Caller::new);

    /** A thread's state as a wave's caller. */
    static final class Caller {
        /**
         * Nesting depth of waves with helpers that this thread is running. Helpers see it above 0 while they run a
         * task.
         */
        int parallelWaves;

        private final Queue<Runnable> afterWave = new ConcurrentLinkedQueue<>();

        /**
         * Runs every queued task, including ones queued by them, and returns {@code waveFailure}, or else the first
         * task's failure, with every later failure suppressed in it.
         */
        @Nullable Throwable runAfterWave(@Nullable Throwable waveFailure) {
            Throwable failure = waveFailure;
            while (true) {
                Runnable task = this.afterWave.poll();
                if (task == null) {
                    return failure;
                }

                try {
                    task.run();
                } catch (Throwable t) {
                    if (failure == null) {
                        failure = t;
                    } else {
                        failure.addSuppressed(t);
                    }
                }
            }
        }
    }

    private CurrentWave() {
    }

    /** The calling thread's state as a wave's caller. */
    static Caller caller() {
        return CALLER.get();
    }

    /** Whether the calling thread belongs to a {@link WorkerPool}. */
    public static boolean isWorkerThread() {
        return Thread.currentThread() instanceof WorkerThread;
    }

    /**
     * True on the thread that is running a wave with helpers (the server thread) until every task has finished. Work it
     * does then overlaps the workers, so it must not run chunk-system work either.
     */
    public static boolean isParallelWaveCaller() {
        return !isWorkerThread() && CALLER.get().parallelWaves > 0;
    }

    /** True in a task of a parallel wave, on a worker or on the thread that runs the wave. */
    public static boolean isInWave() {
        return isWorkerThread() || isParallelWaveCaller();
    }

    /**
     * From any thread of a parallel wave: runs {@code task} once the wave has finished, on the thread that ran it (the
     * server thread), before {@link WorkerPool#runWave} returns. For what is not a wave task's own to do, and rare.
     * Tasks queued by one thread run in order. Outside a parallel wave {@code task} runs now. It is no part of a
     * {@link TickAttempt} that leads to it.
     */
    public static void runAfterParallelWave(Runnable task) {
        Caller caller = Thread.currentThread() instanceof WorkerThread worker ? worker.waveCaller : CALLER.get();
        if (caller == null || caller.parallelWaves == 0) {
            TickAttempt.waiting(task);
        } else {
            caller.afterWave.add(task);
        }
    }
}
