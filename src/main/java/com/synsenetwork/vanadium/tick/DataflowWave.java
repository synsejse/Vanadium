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
 * Runs cheap regions after their lower-coloured conflicts finish. Proper colouring makes the order acyclic, so
 * conflicting work never overlaps and every dependency chain can progress.
 *
 * <p>Ready indices are published once into monotonic slots. Participants reserve a slot and wait on that slot alone,
 * avoiding shared queue polling. Cheap regions complete in tens of microseconds, so spinning on the slot avoids kernel
 * park/unpark latency across colour layers. One that takes much longer is mostly one whose thread the system has
 * suspended, because other work wants the processors too. Then the waiting participants park instead of spinning on the
 * processors that thread needs. Failed regions still release their successors.
 *
 * <p>A {@link RegionGrid} keeps one for all its waves: {@link #plan} takes over a new plan, {@link #reset} starts a
 * wave of the current one, and neither allocates once the arrays are large enough.
 */
final class DataflowWave implements RegionWave {
    /** One counter per 64-byte line: releases of one region do not invalidate a neighbor's line. */
    private static final int STRIDE = 16;

    /** Longer than cheap regions take, so that only a suspended thread is waited for this long. */
    private static final long PARK_AFTER_NANOS = 200_000;

    private int count;
    private int[] neighborStart = new int[0];
    private int[] neighbors = new int[0];
    private int[] colours = new int[0];

    /** Lower-coloured conflicts per region. */
    private int[] inDegree = new int[64];

    /** Regions with no lower-coloured conflicts, in plan order. */
    private int[] initialReady = new int[64];
    private int initialReadyCount;

    private List<? extends Runnable> work = List.of();
    private long[] durations = new long[0];

    /** Unfinished lower-coloured conflicts per region, {@link #STRIDE} apart. */
    private AtomicIntegerArray waiting = new AtomicIntegerArray(0);

    /** Region index + 1 in the order regions became ready; 0 while a slot is unfilled. */
    private AtomicIntegerArray slots = new AtomicIntegerArray(0);

    /** The participant parked on each slot. */
    private AtomicReferenceArray<@Nullable Thread> waiters = new AtomicReferenceArray<>(0);
    private final AtomicInteger published = new AtomicInteger();
    private final AtomicInteger taken = new AtomicInteger();
    private final AtomicReference<@Nullable Throwable> firstFailure = new AtomicReference<>();
    private final AtomicLong busyNanos = new AtomicLong();
    private final Runnable participantLoop = this::participate;
    private final List<Runnable> participantPool = new ArrayList<>();

    /**
     * Takes over a plan of {@code count} regions: the conflicts of region i are {@code neighbors} from neighborStart[i]
     * until neighborStart[i + 1], and conflicting regions differ in colour. Keeps the arrays.
     */
    void plan(int count, int[] neighborStart, int[] neighbors, int[] colours) {
        this.count = count;
        this.neighborStart = neighborStart;
        this.neighbors = neighbors;
        this.colours = colours;
        if (this.inDegree.length < count) {
            this.inDegree = new int[count * 2];
            this.initialReady = new int[count * 2];
        }

        this.initialReadyCount = 0;
        for (int i = 0; i < count; i++) {
            int lower = 0;
            for (int k = neighborStart[i]; k < neighborStart[i + 1]; k++) {
                if (colours[neighbors[k]] < colours[i]) {
                    lower++;
                }
            }
            this.inDegree[i] = lower;
            if (lower == 0) {
                this.initialReady[this.initialReadyCount++] = i;
            }
        }
    }

    /**
     * Starts a wave of the current plan.
     *
     * @param work the runnable for each region (the region itself or a diagnostic wrapper), index-aligned
     * @param durations receives each region's run time
     */
    void reset(List<? extends Runnable> work, long[] durations) {
        this.work = work;
        this.durations = durations;
        if (this.waiting.length() < this.count * STRIDE) {
            this.waiting = new AtomicIntegerArray(Math.max(this.count * STRIDE, this.waiting.length() * 2));
        }
        if (this.slots.length() < this.count) {
            this.slots = new AtomicIntegerArray(Math.max(this.count, this.slots.length() * 2));
            this.waiters = new AtomicReferenceArray<>(this.slots.length());
        }

        for (int i = 0; i < this.count; i++) {
            this.waiting.set(i * STRIDE, this.inDegree[i]);
        }
        // Regions are sorted largest first, so the initially ready ones start in that order.
        for (int i = 0; i < this.initialReadyCount; i++) {
            this.slots.set(i, this.initialReady[i] + 1);
        }
        for (int i = this.initialReadyCount; i < this.count; i++) {
            this.slots.set(i, 0);
        }
        this.published.set(this.initialReadyCount);
        this.taken.set(0);
        this.firstFailure.set(null);
        this.busyNanos.set(0);
    }

    /** Each returns once every region has been taken and run. */
    @Override
    public List<Runnable> participants(int participants) {
        while (this.participantPool.size() < participants) {
            this.participantPool.add(this.participantLoop);
        }
        return this.participantPool.subList(0, participants);
    }

    @Override
    public long busyNanos() {
        return this.busyNanos.get();
    }

    @Override
    public @Nullable Throwable failure() {
        return this.firstFailure.get();
    }

    private void participate() {
        long spent = 0;
        while (true) {
            int slot = this.taken.getAndIncrement();
            if (slot >= this.count) {
                break;
            }

            int entry = this.slots.get(slot);
            int region = (entry != 0 ? entry : this.awaitRegion(slot)) - 1;
            long start = System.nanoTime();
            try {
                this.work.get(region).run();
            } catch (Throwable t) {
                this.firstFailure.compareAndSet(null, t);
            }
            long elapsed = System.nanoTime() - start;
            this.durations[region] = elapsed;
            spent += elapsed;
            this.release(region);
        }
        this.busyNanos.addAndGet(spent);
    }

    /** Waits for {@code slot} to be filled and returns its entry. */
    private int awaitRegion(int slot) {
        long parkAt = System.nanoTime() + PARK_AFTER_NANOS;
        boolean interrupted = false;
        int entry = 0;
        while (entry == 0) {
            if (System.nanoTime() < parkAt) {
                Thread.onSpinWait();
            } else {
                this.waiters.set(slot, Thread.currentThread());
                if (this.slots.get(slot) == 0) {
                    LockSupport.park(this);
                    interrupted |= Thread.interrupted();
                }
                this.waiters.set(slot, null);
            }
            entry = this.slots.get(slot);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return entry;
    }

    /** Lets higher-coloured conflicts of a finished region proceed. */
    private void release(int region) {
        int colour = this.colours[region];
        for (int k = this.neighborStart[region]; k < this.neighborStart[region + 1]; k++) {
            int next = this.neighbors[k];
            if (this.colours[next] > colour && this.waiting.decrementAndGet(next * STRIDE) == 0) {
                this.publish(next);
            }
        }
    }

    private void publish(int region) {
        int slot = this.published.getAndIncrement();
        this.slots.set(slot, region + 1);
        Thread waiter = this.waiters.get(slot);
        if (waiter != null) {
            LockSupport.unpark(waiter);
        }
    }
}
