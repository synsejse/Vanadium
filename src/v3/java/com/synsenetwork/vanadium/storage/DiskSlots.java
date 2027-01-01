package com.synsenetwork.vanadium.storage;

import net.minecraft.util.Util;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Bounds how many region files are read and written at a time. A file gets a slot for one write or a short slice of
 * requests and then goes behind all others that wait, so many operations on one file don't delay those on another.
 *
 * <p>Has no threads of its own: a slot in use is a task of the executor, and an idle one is nothing. Any thread.
 */
final class DiskSlots {
    /**
     * For all levels and kinds of chunk data of the JVM, like Minecraft's pool whose threads it takes. Static because
     * Minecraft also opens storages without a server, to upgrade a world. It holds nothing once they are idle.
     */
    static final DiskSlots SHARED = new DiskSlots(
            Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 4, 16), Util.ioPool());

    private final int limit;
    private final Executor threads;

    /** In nanoseconds, from any origin. */
    private final LongSupplier clock;
    private final Queue<RegionQueue> waiting = new ConcurrentLinkedQueue<>();
    private final AtomicInteger occupied = new AtomicInteger();

    /** @param limit maximum number of files in use at once */
    DiskSlots(int limit, Executor threads) {
        this(limit, threads, System::nanoTime);
    }

    /** @param clock monotonic time in nanoseconds, supplied by the test for reproducible turns */
    DiskSlots(int limit, Executor threads, LongSupplier clock) {
        if (limit < 1) {
            throw new IllegalArgumentException("no operation could run in " + limit + " slots");
        }
        this.limit = limit;
        this.threads = threads;
        this.clock = clock;
    }

    /** Any thread. For measuring the time spent in a slot. */
    long nanoTime() {
        return this.clock.getAsLong();
    }

    /** Runs the file's next turn once there is a slot. Never waits. The file must not be waiting already. */
    void submit(RegionQueue region) {
        this.waiting.add(region);
        if (!this.tryOccupy()) {
            return;
        }

        try {
            this.threads.execute(this::runWaiting);
        } catch (Throwable t) {
            // The file stays in the queue, for whoever gets a slot next.
            this.occupied.decrementAndGet();
            throw t;
        }
    }

    private boolean tryOccupy() {
        int current = this.occupied.get();
        while (current < this.limit && !this.waiting.isEmpty()) {
            if (this.occupied.compareAndSet(current, current + 1)) {
                return true;
            }
            current = this.occupied.get();
        }
        return false;
    }

    private void runWaiting() {
        do {
            try {
                RegionQueue region;
                while ((region = this.waiting.poll()) != null) {
                    if (region.runNext()) {
                        this.waiting.add(region);
                    }
                }
            } finally {
                this.occupied.decrementAndGet();
            }
            // A file that came after the last look at the queue may have found no free slot.
        } while (this.tryOccupy());
    }
}
