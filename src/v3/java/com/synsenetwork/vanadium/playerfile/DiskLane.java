package com.synsenetwork.vanadium.playerfile;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs disk work in the order in which it came, but only so much at a time. Joins and saves have a lane each, so a
 * join never waits behind a save of all players.
 *
 * <p>Has no threads of its own: work that runs is a task of the executor, and an idle lane is nothing. Any thread.
 */
final class DiskLane {
    private final int limit;
    private final Executor threads;
    private final Queue<Runnable> waiting = new ConcurrentLinkedQueue<>();
    private final AtomicInteger running = new AtomicInteger();

    /** @param limit of the tasks at a time */
    DiskLane(int limit, Executor threads) {
        if (limit < 1) {
            throw new IllegalArgumentException("nothing could run in a lane for " + limit + " tasks");
        }
        this.limit = limit;
        this.threads = threads;
    }

    /** Never waits. */
    void execute(Runnable task) {
        this.waiting.add(task);
        this.startNext();
    }

    /** A retry checks that the file still needs writing before it takes a place in the lane. */
    void retryAfter(long delayNanos, Runnable check) {
        CompletableFuture.delayedExecutor(delayNanos, TimeUnit.NANOSECONDS, this.threads).execute(check);
    }

    private void startNext() {
        if (!this.tryOccupy()) {
            return;
        }

        try {
            this.threads.execute(this::runNext);
        } catch (Throwable t) {
            // The task stays in the queue, for whoever gets its place next.
            this.running.decrementAndGet();
            throw t;
        }
    }

    private boolean tryOccupy() {
        int current = this.running.get();
        while (current < this.limit && !this.waiting.isEmpty()) {
            if (this.running.compareAndSet(current, current + 1)) {
                return true;
            }
            current = this.running.get();
        }
        return false;
    }

    private void runNext() {
        try {
            // Two places may have been taken for one task.
            Runnable task = this.waiting.poll();
            if (task != null) {
                task.run();
            }
        } finally {
            this.running.decrementAndGet();
            this.startNext();
        }
    }
}
