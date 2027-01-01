package com.synsenetwork.vanadium.turn;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Gives the owners of a server their turns, on workers of its own. There is no wave, no tick and no thread that hands
 * work out: whoever has something for an owner {@linkplain TurnHandle#signal signals} it, and a worker that has time
 * takes it. An owner's turns never overlap, and a turn that takes long holds up only its owner and one worker.
 *
 * <p>One per server, which closes it. Each owner has a home, the worker that runs it if it can ({@link TurnShard}).
 * With a {@link WorkerPlacement} each worker has a place, and searches its own NUMA node for work before the others.
 * Any thread.
 */
public final class TurnPool implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private static final TurnPriority[] PRIORITIES = TurnPriority.values();

    /** A turn that has not ended, for the watchdog. */
    public record RunningTurn(int worker, TurnHandle handle, long nanos, Thread thread) {
    }

    /** An owner that could have a turn, if a worker had time for it. The wait began when it became ready. */
    public record WaitingOwner(TurnHandle handle, long nanos) {
    }

    /** What {@link System#nanoTime} was when the pool started: its timers count from here. */
    final long startNanos = System.nanoTime();

    final WorkerParking parking;

    private final TurnWorker[] workers;
    private final TurnShard[] shards;
    private final BiConsumer<TurnHandle, Throwable> failures;
    /** Null if the system chooses where the workers run. */
    private final @Nullable PlacementStart placement;

    private final int backgroundWorkers;
    private final AtomicInteger runningBackground = new AtomicInteger();

    private volatile boolean closed;

    /**
     * @param capacity how many owners there can be at a time; rounded up to a multiple of 64 per worker
     * @param backgroundWorkers how many of the workers may run {@link TurnPriority#BACKGROUND} turns at a time
     * @param failures hears what a turn threw, on its worker. The owner has no other turn, and the others go on. It
     *                 must not {@link #close} the pool, but ask the server to stop
     */
    public TurnPool(int workers, int capacity, int backgroundWorkers, BiConsumer<TurnHandle, Throwable> failures) {
        this(workers, capacity, backgroundWorkers, failures, null);
    }

    private TurnPool(int workers, int capacity, int backgroundWorkers, BiConsumer<TurnHandle, Throwable> failures,
                     @Nullable WorkerPlacement placement) {
        if (workers < 1 || capacity < 1) {
            throw new IllegalArgumentException("a pool needs workers and capacity, not " + workers + " and "
                    + capacity);
        }
        if (backgroundWorkers < 1 || backgroundWorkers > workers) {
            throw new IllegalArgumentException(backgroundWorkers + " background workers of " + workers);
        }

        this.backgroundWorkers = backgroundWorkers;
        this.failures = failures;
        this.placement = placement == null ? null : new PlacementStart(placement);
        int slots = Math.multiplyExact(Math.ceilDiv(Math.ceilDiv(capacity, workers), Long.SIZE), Long.SIZE);
        this.shards = new TurnShard[workers];
        this.workers = new TurnWorker[workers];
        for (int i = 0; i < workers; i++) {
            this.shards[i] = new TurnShard(this, slots);
            this.workers[i] = new TurnWorker(this, i, placement == null ? null : new WorkerLocality(i, placement));
        }
        this.parking = new WorkerParking(this, this.workers);
        boolean started = false;
        try {
            for (TurnWorker worker : this.workers) {
                worker.start();
            }
            if (this.placement != null) {
                this.placement.await();
            }
            started = true;
        } finally {
            if (!started) {
                this.close();
            }
        }
    }

    /**
     * A pool whose workers run where the placement says. All of them are there when this returns. The other parameters
     * are the constructor's.
     *
     * @throws IllegalStateException if a worker could not get its place. None of the threads is left then
     */
    public static TurnPool placed(WorkerPlacement placement, int capacity, int backgroundWorkers,
                                  BiConsumer<TurnHandle, Throwable> failures) {
        return new TurnPool(placement.workerCount(), capacity, backgroundWorkers, failures, placement);
    }

    /** Whether the workers have places, so that {@link #remoteTurns} can be asked. */
    public boolean isPlaced() {
        return this.placement != null;
    }

    public int workerCount() {
        return this.workers.length;
    }

    /** How many of the workers may run {@link TurnPriority#BACKGROUND} turns at a time. */
    public int backgroundWorkerCount() {
        return this.backgroundWorkers;
    }

    /**
     * Takes an owner in; it has no turn until it is signalled or its timer goes off. Returns null if the pool is full
     * or closed.
     *
     * @param preferredWorker its home, unless that one has no place left
     */
    public @Nullable TurnHandle admit(TurnPriority priority, int preferredWorker, Turn turn) {
        if (preferredWorker < 0 || preferredWorker >= this.shards.length) {
            throw new IllegalArgumentException("no worker " + preferredWorker + " of " + this.shards.length);
        }

        for (int i = 0; i < this.shards.length && !this.closed; i++) {
            int home = (preferredWorker + i) % this.shards.length;
            TurnHandle handle = this.shards[home].admit(home, priority, turn);
            if (handle != null) {
                return handle;
            }
        }
        return null;
    }

    /** Gives every owner a turn to ask anew what is due, after a {@link TurnClock} was changed. */
    public void signalAll() {
        for (TurnShard shard : this.shards) {
            shard.signalAll();
        }
    }

    /** The turns that run at this moment. */
    public List<RunningTurn> runningTurns() {
        List<RunningTurn> turns = new ArrayList<>();
        for (TurnWorker worker : this.workers) {
            RunningTurn turn = worker.runningTurn();
            if (turn != null) {
                turns.add(turn);
            }
        }
        return turns;
    }

    /** What the workers have done since the start, for reports. It reads every worker's counters and stops none. */
    public PoolUsage usage() {
        long[] busyNanos = new long[this.workers.length];
        long[] turns = new long[PRIORITIES.length];
        long[] awayTurns = new long[PRIORITIES.length];
        long[][] delays = new long[PRIORITIES.length][DelayBuckets.COUNT];
        for (int i = 0; i < this.workers.length; i++) {
            busyNanos[i] = this.workers[i].busyNanos();
            for (TurnPriority priority : PRIORITIES) {
                turns[priority.ordinal()] += this.workers[i].endedTurns(priority);
                awayTurns[priority.ordinal()] += this.workers[i].awayTurns(priority);
                this.workers[i].addDelays(priority, delays[priority.ordinal()]);
            }
        }
        return new PoolUsage(this.now(), busyNanos, turns, awayTurns, delays);
    }

    /**
     * How many turns of a priority have begun on another NUMA node than their owner's home since the start, for
     * reports.
     *
     * @throws IllegalStateException if the workers have no places, because nobody knows then
     */
    public long remoteTurns(TurnPriority priority) {
        if (this.placement == null) {
            throw new IllegalStateException("the workers of this pool have no NUMA nodes");
        }

        long remote = 0;
        for (TurnWorker worker : this.workers) {
            remote += worker.remoteTurns(priority);
        }
        return remote;
    }

    /** How many owners of a priority wait for a worker at this moment. It looks at every slot, so only for reports. */
    public int waitingOwners(TurnPriority priority) {
        int waiting = 0;
        for (TurnShard shard : this.shards) {
            waiting += shard.waiting(priority);
        }
        return waiting;
    }

    /**
     * The owner of a priority that has waited for a worker for longest, or null if none waits or the pool is closed.
     * One whose turn runs doesn't wait, also if it was signalled again, nor does one with a timer that no worker has
     * seen go off. It looks at every slot, so only for reports.
     */
    public @Nullable WaitingOwner longestWaiting(TurnPriority priority) {
        if (this.closed) {
            return null;
        }

        long now = this.now();
        WaitingOwner longest = null;
        for (TurnShard shard : this.shards) {
            WaitingOwner waiting = shard.longestWaiting(priority, now);
            if (waiting != null && (longest == null || waiting.nanos() > longest.nanos())) {
                longest = waiting;
            }
        }
        return longest;
    }

    /** How many owners are admitted at this moment. It looks at every slot, so only for reports. */
    public int ownerCount() {
        int owners = 0;
        for (TurnShard shard : this.shards) {
            owners += shard.owners();
        }
        return owners;
    }

    public boolean isClosed() {
        return this.closed;
    }

    /**
     * Ends the pool and waits for the turns that run. Others don't begin any more, whether signalled or not: who needs
     * them done waits for that first. An interrupt doesn't end the wait. Calling it again only waits.
     */
    @Override
    public void close() {
        if (Thread.currentThread() instanceof TurnWorker worker && worker.belongsTo(this)) {
            throw new IllegalStateException("a turn can't close its own pool, which waits for the turn");
        }

        this.closed = true;
        this.parking.wakeAll();
        boolean interrupted = false;
        for (TurnWorker worker : this.workers) {
            while (worker.isAlive()) {
                try {
                    worker.join();
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** For a worker before its first turn. False if it did not get its place, and has to end. */
    boolean enterPlace(int worker) {
        return this.placement == null || this.placement.enter(worker);
    }

    /** Nanoseconds since the start. */
    long now() {
        return System.nanoTime() - this.startNanos;
    }

    TurnShard shard(int home) {
        return this.shards[home];
    }

    /** Whether an owner waits that a worker could run now. */
    boolean hasReady() {
        boolean background = this.runningBackground.get() < this.backgroundWorkers;
        for (TurnShard shard : this.shards) {
            for (TurnPriority priority : PRIORITIES) {
                if ((priority != TurnPriority.BACKGROUND || background) && shard.hasReady(priority)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** When the first timer has to be looked at, in nanoseconds since the start, or {@link TimerWheel#NONE}. */
    long nextTimer() {
        long next = TimerWheel.NONE;
        for (TurnShard shard : this.shards) {
            next = Math.min(next, shard.timers.nextSweep());
        }
        return next;
    }

    /** False if as many background turns run as may. */
    boolean beginBackground() {
        int running;
        do {
            running = this.runningBackground.get();
            if (running == this.backgroundWorkers) {
                return false;
            }
        } while (!this.runningBackground.compareAndSet(running, running + 1));
        return true;
    }

    void endBackground() {
        this.runningBackground.decrementAndGet();
    }

    void reportFailure(TurnHandle handle, Throwable failure) {
        try {
            this.failures.accept(handle, failure);
        } catch (Throwable t) {
            // The worker has to go on for the other owners.
            if (t != failure) {
                failure.addSuppressed(t);
            }
            LOGGER.error("A turn failed, and so did the report of it", failure);
        }
    }
}
