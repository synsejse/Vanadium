package com.synsenetwork.vanadium.turn;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** The start of a {@link TurnPool} with a {@link WorkerPlacement}: whoever starts it hears whether all are in place. */
final class PlacementStart {
    private final WorkerPlacement placement;
    /** The workers that have not tried yet. */
    private final CountDownLatch missing;
    /** The first one. */
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    PlacementStart(WorkerPlacement placement) {
        this.placement = placement;
        this.missing = new CountDownLatch(placement.workerCount());
    }

    /** On the worker's own thread. False if it did not get its place, which {@link #await} then reports. */
    boolean enter(int worker) {
        try {
            this.placement.enter(worker);
            return true;
        } catch (Throwable t) {
            this.failure.compareAndSet(null, t);
            return false;
        } finally {
            this.missing.countDown();
        }
    }

    /** Once all workers were started. An interrupt doesn't end the wait, which is for a few system calls. */
    void await() {
        boolean interrupted = false;
        while (true) {
            try {
                this.missing.await();
                break;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }

        Throwable failed = this.failure.get();
        if (failed != null) {
            throw new IllegalStateException("The workers could not be placed: " + failed.getMessage(), failed);
        }
    }
}
