package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs every planned region of a stage by dynamic claiming; used for heavy regions (see {@link TickScheduler}). A
 * region may start whenever none of its conflicts (within the isolation distance, see {@link RegionGrid}) is running,
 * so heavy regions pack as tightly as the conflicts allow instead of following a fixed order.
 *
 * <p>Claim protocol (all state accesses are volatile and therefore sequentially consistent): a participant moves a
 * region from PENDING to TRYING, then inspects its conflicts. A RUNNING one makes it back off. For a TRYING one the
 * higher-index region backs off and the lower-index region waits for it to resolve. Two conflicting claimants each
 * write their own state before reading the other's, so at least one observes the other: both can never pass. Waits only
 * point to higher indices, so they cannot form a cycle.
 *
 * <p>Claim attempts first read the conflicts and write nothing when one is busy, so idle participants do not bounce the
 * state lines that running regions and other scanners read. Once every remaining region is already RUNNING
 * ({@link #NO_PENDING}), idle participants return at once rather than spinning through the tail. When pending regions
 * remain but all are conflict-blocked, idle participants spin briefly and then park on per-participant waiter slots;
 * each finishing region unparks only as many parked waiters as neighbors it potentially freed (or all waiters once
 * {@link #remaining} hits 0), avoiding thundering-herd rescans across 30+ threads.
 *
 * <p>Regions are tried in plan order (heaviest first); tasks within a region run in enqueue order. Conflicting regions
 * run in an order that varies between ticks. A failing region counts as done.
 */
final class ClaimWave implements RegionWave {
    private static final int PENDING = 0;
    private static final int TRYING = 1;
    private static final int RUNNING = 2;
    private static final int DONE = 3;

    /** What {@link #claimAndRunOne} returns instead of a run time. */
    private static final long BLOCKED = -1;
    private static final long NO_PENDING = -2;

    private static final int SPIN_BATCH = 64;
    private static final long PARK_AFTER_NANOS = 30_000;

    /** One state per 64-byte line: claims on one region do not invalidate a neighbor's line. */
    private static final int STRIDE = 16;

    private final List<? extends Runnable> work;
    private final int[] neighborStart;
    private final int[] neighbors;
    private final long[] durations;
    private final int count;

    /** Per region, {@link #STRIDE} apart. */
    private final AtomicIntegerArray states;
    private final AtomicInteger remaining;

    /** Every region before this one is done. */
    private final AtomicInteger firstPending = new AtomicInteger();
    private final AtomicReference<@Nullable Throwable> firstFailure = new AtomicReference<>();
    private final AtomicLong busyNanos = new AtomicLong();

    /**
     * @param work the runnable for each region (the region itself or a diagnostic wrapper), index-aligned
     * @param neighborStart conflicts of region i are {@code neighbors} from neighborStart[i] until neighborStart[i + 1]
     * @param durations receives each region's run time
     */
    ClaimWave(List<? extends Runnable> work, int[] neighborStart, int[] neighbors, long[] durations) {
        this.work = work;
        this.neighborStart = neighborStart;
        this.neighbors = neighbors;
        this.durations = durations;
        this.count = work.size();
        this.states = new AtomicIntegerArray(this.count * STRIDE);
        this.remaining = new AtomicInteger(this.count);
    }

    /** Each returns once every region has finished or no pending regions remain. */
    @Override
    public List<Runnable> participants(int participants) {
        AtomicReferenceArray<@Nullable Thread> waiters = new AtomicReferenceArray<>(participants);
        List<Runnable> loops = new ArrayList<>(participants);
        for (int i = 0; i < participants; i++) {
            int slot = i;
            loops.add(() -> this.participate(slot, waiters));
        }
        return loops;
    }

    @Override
    public long busyNanos() {
        return this.busyNanos.get();
    }

    private void participate(int slot, AtomicReferenceArray<@Nullable Thread> waiters) {
        long spent = 0;
        boolean interrupted = false;
        while (true) {
            int seen = this.remaining.get();
            if (seen == 0) {
                break;
            }

            long ran = this.claimAndRunOne(waiters);
            if (ran >= 0) {
                spent += ran;
                continue;
            }
            if (ran == NO_PENDING) {
                break;
            }

            // All remaining pending regions are blocked by running conflicts.
            interrupted |= this.awaitProgress(seen, slot, waiters);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        this.busyNanos.addAndGet(spent);

        // Whoever ran the failing region gets here after it, so at least that participant throws.
        Throwable failure = this.firstFailure.get();
        if (failure != null) {
            throw WorkerPool.unchecked(failure);
        }
    }

    /**
     * Spins briefly, then parks, while {@code seen} regions remain; returns whether the thread was interrupted
     * meanwhile.
     */
    private boolean awaitProgress(int seen, int slot, AtomicReferenceArray<@Nullable Thread> waiters) {
        boolean interrupted = false;
        int spins = 0;
        long parkAt = 0;
        while (this.remaining.get() == seen) {
            if (spins < SPIN_BATCH) {
                spins++;
                Thread.onSpinWait();
                continue;
            }

            long now = System.nanoTime();
            if (parkAt == 0) {
                parkAt = now + PARK_AFTER_NANOS;
            }
            if (now < parkAt) {
                spins = 0;
                continue;
            }

            waiters.set(slot, Thread.currentThread());
            if (this.remaining.get() == seen) {
                LockSupport.park(this);
                interrupted |= Thread.interrupted();
            }
            waiters.set(slot, null);
        }
        return interrupted;
    }

    /**
     * Runs one claimable region and returns its run time, {@link #BLOCKED} if pending/trying regions still exist but
     * none could be claimed, or {@link #NO_PENDING} if every unfinished region is already RUNNING.
     */
    private long claimAndRunOne(AtomicReferenceArray<@Nullable Thread> waiters) {
        int start = this.firstPending.get();
        boolean sawPending = false;
        for (int i = start; i < this.count; i++) {
            int state = this.states.get(i * STRIDE);
            if (state == DONE) {
                if (i == start) {
                    // Advance the shared low-water mark over the finished prefix.
                    this.firstPending.compareAndSet(i, i + 1);
                    start = i + 1;
                }
                continue;
            }
            if (state == RUNNING) {
                continue;
            }

            sawPending = true;
            if (state != PENDING || this.isBlocked(i) || !this.tryClaim(i)) {
                continue;
            }

            long begin = System.nanoTime();
            try {
                this.work.get(i).run();
            } catch (Throwable t) {
                this.firstFailure.compareAndSet(null, t);
            }
            long elapsed = System.nanoTime() - begin;
            this.durations[i] = elapsed;
            this.states.set(i * STRIDE, DONE);
            this.wakeWaiters(i, this.remaining.decrementAndGet(), waiters);
            return elapsed;
        }
        return sawPending ? BLOCKED : NO_PENDING;
    }

    /**
     * Wakes all parked waiters when the wave finishes ({@code left} is 0), or at most as many parked waiters as
     * neighbors of {@code region} that are now potentially runnable (including TRYING neighbors in case one backs off
     * concurrently).
     */
    private void wakeWaiters(int region, int left, AtomicReferenceArray<@Nullable Thread> waiters) {
        int budget = left == 0 ? waiters.length() : this.countFreed(region, waiters.length());
        for (int slot = 0; slot < waiters.length() && budget > 0; slot++) {
            Thread waiter = waiters.getAndSet(slot, null);
            if (waiter != null) {
                LockSupport.unpark(waiter);
                budget--;
            }
        }
    }

    /** Up to {@code most} neighbors of a finished {@code region} that may run now. */
    private int countFreed(int region, int most) {
        int freed = 0;
        for (int k = this.neighborStart[region]; k < this.neighborStart[region + 1] && freed < most; k++) {
            int neighbor = this.neighbors[k];
            int state = this.states.get(neighbor * STRIDE);
            if (state == TRYING || (state == PENDING && !this.isBlocked(neighbor))) {
                freed++;
            }
        }
        return freed;
    }

    /** Read-only precheck: a claim attempt that would back off writes nothing. */
    private boolean isBlocked(int region) {
        for (int k = this.neighborStart[region]; k < this.neighborStart[region + 1]; k++) {
            int state = this.states.get(this.neighbors[k] * STRIDE);
            if (state == RUNNING || state == TRYING) {
                return true;
            }
        }
        return false;
    }

    private boolean tryClaim(int region) {
        if (!this.states.compareAndSet(region * STRIDE, PENDING, TRYING)) {
            return false;
        }

        for (int k = this.neighborStart[region]; k < this.neighborStart[region + 1]; k++) {
            int neighbor = this.neighbors[k];
            while (true) {
                int state = this.states.get(neighbor * STRIDE);
                if (state == RUNNING || (state == TRYING && neighbor < region)) {
                    this.states.set(region * STRIDE, PENDING);
                    return false;
                }
                if (state != TRYING) {
                    break;
                }

                // A higher-index claimant resolves without waiting for this one.
                Thread.onSpinWait();
            }
        }
        this.states.set(region * STRIDE, RUNNING);
        return true;
    }
}
