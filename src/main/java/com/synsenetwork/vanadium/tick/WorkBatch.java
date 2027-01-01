package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * What a {@link WorkerPool} publishes to its workers: a wave's tasks and how far they are claimed and finished, or with
 * no tasks a wake-up only ({@link WorkerPool#tickStarted}).
 */
final class WorkBatch {
    /** Indexes of {@link #counters}. */
    private static final int NEXT = 0;
    private static final int REMAINING = 16;
    private static final int WAKE = 32;
    private static final int EMPTY_PHASES = 48;

    /** Longs per 64-byte cache line. */
    private static final int CELLS_PER_LINE = 8;

    /** In about so many claims a participant takes its share of a wave that is claimed in list order. */
    private static final int CLAIMS_PER_SHARE = 8;

    /** A task claimed from the front of a cell. */
    private static final long ONE_FROM_FRONT = 1L << 32;

    private final List<? extends Runnable> tasks;
    private final int taskCount;

    /** Workers that may join, those with the lowest indexes. */
    private final int helpers;

    /** The thread that runs the wave, null for a wake-up. */
    private final @Nullable Thread waiter;

    /** The waiter's state when the wave has helpers, for {@link CurrentWave#runAfterParallelWave}. */
    private final CurrentWave.@Nullable Caller caller;

    /** {@link WaveHomes}' phases and homes; 0 for a wave claimed in list order. */
    private final int phases;
    private final int homeCount;

    /**
     * Slots per home in {@link #cells}, a whole number of cache lines: a home's cells share lines only with each other.
     * Home h starts at (h + 1) strides; the first and last stride are padding, so no other object's fields (this
     * batch's, read on every claim) share a line with a cell that is written.
     */
    private final int stride;

    /**
     * A homed wave's unclaimed tasks: per home and phase, the next task from the front (high half) and the end (low
     * half). The home's owner claims from the front, others from the end. Copied from {@link WaveHomes} by the caller,
     * so a late helper never reads the caller's layout.
     */
    private final @Nullable AtomicLongArray cells;

    /** Several only when they greatly outnumber participants. Cells are always claimed singly. */
    private final int tasksPerClaim;

    /**
     * Claim cursor, completion counter, wake cursor and, for a homed wave, its leading phases some participant found
     * empty (so others skip scanning them; cells never refill), 64 bytes apart so they never share a cache line.
     */
    private final AtomicIntegerArray counters = new AtomicIntegerArray(EMPTY_PHASES + 1);
    private final AtomicReference<@Nullable Throwable> error = new AtomicReference<>();
    private final AtomicLong busyNanos = new AtomicLong();
    private volatile boolean waiterParked;
    private volatile boolean waking;

    /** @param mostPerClaim tasks that a claim in list order takes at most */
    WorkBatch(List<? extends Runnable> tasks, int helpers, @Nullable Thread waiter, CurrentWave.@Nullable Caller caller,
              @Nullable WaveHomes homes, int mostPerClaim) {
        this.tasks = tasks;
        this.taskCount = tasks.size();
        this.helpers = helpers;
        this.waiter = waiter;
        this.caller = caller;
        this.phases = homes != null ? homes.phases() : 0;
        this.homeCount = homes != null ? homes.homes() : 0;
        this.stride = Math.max(1, Math.ceilDiv(this.phases, CELLS_PER_LINE)) * CELLS_PER_LINE;
        this.cells = homes != null ? this.copyCells(homes) : null;
        this.tasksPerClaim = Math.clamp(this.taskCount / ((helpers + 1) * CLAIMS_PER_SHARE), 1, mostPerClaim);
        this.counters.set(REMAINING, this.taskCount);
    }

    /** Wakes {@code helpers} workers for the waves to come. */
    static WorkBatch wakeUp(int helpers) {
        return new WorkBatch(List.of(), helpers, null, null, null, 1);
    }

    private AtomicLongArray copyCells(WaveHomes homes) {
        int cellCount = this.phases * this.homeCount;
        if (homes.start(0) != 0 || homes.start(cellCount) != this.taskCount) {
            throw new IllegalArgumentException("homes do not cover the wave");
        }

        AtomicLongArray cells = new AtomicLongArray((this.homeCount + 2) * this.stride);
        for (int cell = 0; cell < cellCount; cell++) {
            int slot = this.cellSlot(cell % this.homeCount, cell / this.homeCount);
            cells.set(slot, ((long) homes.start(cell) << 32) | homes.start(cell + 1));
        }
        return cells;
    }

    private int cellSlot(int home, int phase) {
        return (home + 1) * this.stride + phase;
    }

    int helpers() {
        return this.helpers;
    }

    CurrentWave.@Nullable Caller caller() {
        return this.caller;
    }

    /** What participants spent claiming and running tasks, together; complete after the barrier. */
    long busyNanos() {
        return this.busyNanos.get();
    }

    /** Whether joining helpers wake others first. */
    boolean isWaking() {
        return this.waking;
    }

    /** By the caller, when some helper may be parked. */
    void startWaking() {
        this.waking = true;
    }

    /**
     * Whether no task is left to claim: a worker that has not seen this batch could not help it. A homed wave reports
     * it once a participant has found every cell empty.
     */
    private boolean isFullyClaimed() {
        return this.cells != null
                ? this.counters.get(EMPTY_PHASES) >= this.phases : this.counters.get(NEXT) >= this.taskCount;
    }

    /**
     * {@link WorkerPool#latestWaveProgress}. A participant counts the tasks it ran as finished only when it runs out of
     * work, so every task of a participant still running counts as unfinished.
     */
    String progress() {
        if (this.taskCount == 0) {
            return "no parallel wave since the tick started";
        }

        int unclaimed = 0;
        if (this.cells == null) {
            unclaimed = Math.max(0, this.taskCount - this.counters.get(NEXT));
        } else {
            for (int home = 0; home < this.homeCount; home++) {
                for (int phase = 0; phase < this.phases; phase++) {
                    long state = this.cells.get(this.cellSlot(home, phase));
                    unclaimed += Math.max(0, (int) state - (int) (state >>> 32));
                }
            }
        }
        int finished = this.taskCount - this.counters.get(REMAINING);
        return finished + " of " + this.taskCount + " tasks finished, " + unclaimed + " unclaimed, "
                + (this.helpers + 1) + " participants";
    }

    /**
     * Takes helper indices from the wake cursor and unparks those workers that are parked, until {@code limit} were
     * unparked, every helper has been taken, or no task is left to claim (a worker woken then would find nothing). Each
     * index is taken once, so every helper is checked by exactly one thread, and that thread has seen this batch
     * published: the Dekker pairing with {@link WorkerPool.WorkerThread} holds whoever wakes. Reads only counters,
     * never the task list. Returns the number unparked.
     */
    int wake(WorkerPool.WorkerThread[] workers, int limit) {
        int unparked = 0;
        while (unparked < limit && (this.taskCount == 0 || !this.isFullyClaimed())) {
            int index = this.counters.getAndIncrement(WAKE);
            if (index >= this.helpers) {
                break;
            }
            if (workers[index].wake()) {
                unparked++;
            }
        }
        return unparked;
    }

    /**
     * Claims and runs tasks as participant {@code slot} (the caller is {@link WorkerPool#CALLER_SLOT}, worker i is
     * i + 1).
     */
    void participate(int slot) {
        if (this.taskCount == 0) {
            return;
        }
        if (this.cells != null) {
            this.participateHomed(slot, this.cells);
            return;
        }

        int done = 0;
        long begin = 0;
        // A late helper uses the saved count and never reads a list already reused by the caller.
        while (true) {
            int start = this.counters.getAndAdd(NEXT, this.tasksPerClaim);
            if (start >= this.taskCount) {
                break;
            }

            if (done == 0) {
                begin = System.nanoTime();
            }
            int end = Math.min(this.taskCount, start + this.tasksPerClaim);
            for (int i = start; i < end; i++) {
                this.runTask(i);
            }
            done += end - start;
        }
        if (done > 0) {
            this.finish(done, begin);
        }
    }

    /**
     * A homed wave: phase by phase, this slot's own homes ({@link WaveHomes} says which) from their fronts, then every
     * other home of the phase from its end, nearest home first, then the next phase. Every phase is claimed out before
     * a participant starts the next, as a list-order claim would, but each slot runs the same homes every wave while
     * the layout stays the same.
     *
     * <p>The loops are split into small methods ({@link #runPhase}, {@link #drainOwn}, {@link #drainOther}) so that
     * each is compiled on its own and every activation is short: a long-running activation stays interpreted after a
     * deoptimization until it returns.
     */
    private void participateHomed(int slot, AtomicLongArray cells) {
        long begin = System.nanoTime();
        int done = 0;
        for (int phase = 0; phase < this.phases; phase++) {
            done += this.runPhase(slot, cells, phase);
        }
        if (done > 0) {
            this.finish(done, begin);
        }
    }

    /** One phase of {@link #participateHomed}; returns the tasks this participant ran. */
    private int runPhase(int slot, AtomicLongArray cells, int phase) {
        if (this.counters.get(EMPTY_PHASES) > phase) {
            return 0;
        }

        int done = 0;
        for (int home = slot; home < this.homeCount; home += this.helpers + 1) {
            done += this.drainOwn(cells, this.cellSlot(home, phase));
        }
        for (int step = 1; step < this.homeCount; step++) {
            // +1, -1, +2, -2, …: every other home once.
            int offset = (step & 1) == 1 ? (step + 1) / 2 : -(step / 2);
            done += this.drainOther(cells, this.cellSlot(Math.floorMod(slot + offset, this.homeCount), phase));
        }
        if (this.counters.get(EMPTY_PHASES) <= phase) {
            this.counters.accumulateAndGet(EMPTY_PHASES, phase + 1, Math::max);
        }
        return done;
    }

    /** Claims and runs the tasks of an own cell from its front until none is left; returns how many ran. */
    private int drainOwn(AtomicLongArray cells, int slot) {
        int done = 0;
        while (true) {
            long state = cells.get(slot);
            int next = (int) (state >>> 32);
            if (next >= (int) state) {
                return done;
            }
            if (cells.compareAndSet(slot, state, state + ONE_FROM_FRONT)) {
                this.runTask(next);
                done++;
            }
        }
    }

    /** Claims and runs the tasks of another's cell from its end until none is left; returns how many ran. */
    private int drainOther(AtomicLongArray cells, int slot) {
        int done = 0;
        while (true) {
            long state = cells.get(slot);
            int end = (int) state;
            if ((int) (state >>> 32) >= end) {
                return done;
            }
            if (cells.compareAndSet(slot, state, state - 1)) {
                this.runTask(end - 1);
                done++;
            }
        }
    }

    /**
     * Runs one task, recording its failure. Every wave's tasks, homed or not and of every stage, run through this one
     * call site, so its receiver types are many and the JIT calls them instead of inlining one: inlined, an entity tick
     * made the claim loops' compiled code too large, and slow when the compiler gave up.
     */
    private void runTask(int index) {
        try {
            this.tasks.get(index).run();
        } catch (Throwable t) {
            this.error.compareAndSet(null, t);
        }
    }

    /**
     * A participant has run {@code done} tasks since {@code begin}. Busy time is recorded before completion so the
     * caller reads it complete after the barrier.
     */
    private void finish(int done, long begin) {
        this.busyNanos.addAndGet(System.nanoTime() - begin);
        if (this.counters.addAndGet(REMAINING, -done) == 0 && this.waiterParked) {
            LockSupport.unpark(this.waiter);
        }
    }

    /** The caller's wait for the tail: it spins up to {@code spinNanos}, then parks until the last task finishes. */
    void awaitCompletion(long spinNanos) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + spinNanos;
        while (this.counters.get(REMAINING) != 0) {
            if (System.nanoTime() < deadline) {
                Thread.onSpinWait();
                continue;
            }

            this.waiterParked = true;
            if (this.counters.get(REMAINING) != 0) {
                LockSupport.park(this);
            }
            this.waiterParked = false;
            if (Thread.interrupted()) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }

        Throwable failure = this.error.get();
        if (failure != null) {
            throw new RuntimeException("Vanadium worker task failed", failure);
        }
    }
}
