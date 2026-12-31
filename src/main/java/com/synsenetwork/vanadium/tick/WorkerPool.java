package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.RandomAccess;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongBinaryOperator;
import java.util.function.LongConsumer;

/**
 * Persistent workers with caller participation and a full barrier per wave. Dispatch uses a volatile work batch and
 * Dekker wake-ups; small waves use low-numbered workers. Claims and completions are batched to reduce contention
 * ({@link WorkBatch}). Tick-path locks must work on both the caller and workers.
 *
 * <p>Wake-up fans out: the caller unparks at most {@link #CALLER_WAKES} parked helpers, and every helper that joins a
 * waking batch unparks further ones from the batch's shared wake cursor before it claims work, so the server thread
 * never issues a wake-up per worker. Idle workers spin for {@link SpinPolicy}'s budget, which follows the server's tick
 * events, then park. Between ticks, {@link IdleWorkers} decides whether they park until the next tick's start wakes
 * them, or keep spinning.
 *
 * <p>A wave is claimed in list order through one shared cursor, or, given {@link WaveHomes}, home by home: each
 * participant runs its own homes' tasks first and takes others' only when it has none left, so the same tasks (and the
 * data they touch) stay on the same thread from wave to wave.
 */
public final class WorkerPool implements AutoCloseable {
    /** The wave caller's participant slot in a homed wave; worker i is slot i + 1. */
    static final int CALLER_SLOT = 0;

    /**
     * Parked helpers the caller unparks itself; each of them unparks more. Two start the fan-out on two threads while
     * costing the server thread only two wake-ups.
     */
    static final int CALLER_WAKES = 2;

    /**
     * Least caller spin while waiting for the wave tail before parking; {@link SpinPolicy#callerSpinNanos} raises it
     * under pressure.
     */
    private static final long CALLER_SPIN_FLOOR_NANOS = 200_000;

    /**
     * How long past the due time {@link IdleWorkers#HOT} workers keep spinning for a tick that has not started: the
     * server thread's own wake-up and packet handling come first. A tick that starts later wakes them.
     */
    private static final long HOT_GRACE_NANOS = 1_000_000;

    private static final LongBinaryOperator SET_BIT = (word, bit) -> word | bit;
    private static final LongBinaryOperator CLEAR_BIT = (word, bit) -> word & ~bit;

    /** Points on a worker's way to parking, for tests that publish a wave inside the race window. */
    enum ParkPoint { BEFORE_ANNOUNCE, BEFORE_RECHECK, BEFORE_PARK }

    /** For tests. */
    @FunctionalInterface
    interface ParkHook {
        void at(int worker, ParkPoint point);
    }

    /** Runs what its pool publishes; between batches it spins for a while, then parks. */
    static final class WorkerThread extends TickThread {
        private final WorkerPool pool;
        private final int index;
        private volatile boolean parked;

        private WorkerThread(WorkerPool pool, int index) {
            super("Vanadium-Worker-" + (index + 1));
            this.pool = pool;
            this.index = index;
            this.setDaemon(true);
        }

        /**
         * Dekker pairing with {@link #park}: the batch is published before {@link #parked} is read. Returns whether it
         * unparked.
         */
        boolean wake() {
            if (!this.parked) {
                return false;
            }

            LockSupport.unpark(this);
            return true;
        }

        /**
         * A worker that has parked parks again on a stray return instead of spinning: it only leaves for work or for
         * close.
         */
        @Override
        public void run() {
            WorkBatch seen = null;
            long idleSince = System.nanoTime();
            boolean rested = false;
            while (true) {
                WorkBatch batch = this.pool.current.get();
                if (batch != seen) {
                    seen = batch;
                    if (batch != null && this.index < batch.helpers()) {
                        // Waking first: workers woken now start while this one claims.
                        if (batch.isWaking()) {
                            batch.wake(this.pool.workers, Integer.MAX_VALUE);
                        }
                        this.waveCaller = batch.caller();
                        batch.participate(this.index + 1);
                        this.waveCaller = null;
                        idleSince = System.nanoTime();
                        rested = false;
                    }
                    continue;
                }

                if (this.pool.closed) {
                    return;
                }
                if (!rested) {
                    long now = System.nanoTime();
                    SpinPolicy spin = this.pool.spin;
                    if (now - idleSince < spin.workerSpinNanos() || spin.spinUntil() - now > 0) {
                        Thread.onSpinWait();
                        continue;
                    }
                }
                rested |= this.park(seen);
            }
        }

        /**
         * Parks, unless a batch after {@code seen} is there or the pool has closed; returns whether it did.
         * {@link #parked} and the pool's parked bit are written before {@link WorkerPool#current} is read again, and a
         * waker reads them after publishing. Either the waker sees the park announced and unparks (the permit survives
         * until the park), or this thread's recheck sees the new batch.
         */
        private boolean park(@Nullable WorkBatch seen) {
            this.reach(ParkPoint.BEFORE_ANNOUNCE);
            this.parked = true;
            this.pool.parkedBits.getAndAccumulate(this.index >>> 6, 1L << this.index, SET_BIT);
            this.reach(ParkPoint.BEFORE_RECHECK);
            boolean idle = this.pool.current.get() == seen && !this.pool.closed;
            if (idle) {
                this.reach(ParkPoint.BEFORE_PARK);
                LockSupport.park(this.pool);
            }
            this.pool.parkedBits.getAndAccumulate(this.index >>> 6, 1L << this.index, CLEAR_BIT);
            this.parked = false;
            // Pool threads are never interrupted for control; ignore strays.
            Thread.interrupted();
            return idle;
        }

        private void reach(ParkPoint point) {
            ParkHook hook = this.pool.parkHook;
            if (hook != null) {
                hook.at(this.index, point);
            }
        }
    }

    private final SpinPolicy spin;

    /** Parked helpers the caller unparks itself; {@link Integer#MAX_VALUE} is the serial loop, kept for benchmarks. */
    private final int callerWakes;

    private final WorkerThread[] workers;

    /** The latest batch: a wave, or a tick start's wake-up. Only the thread that runs waves publishes. */
    private final AtomicReference<@Nullable WorkBatch> current = new AtomicReference<>();

    private volatile boolean closed;

    /**
     * One bit per worker between announcing a park and leaving it; the caller reads the bits of a wave's helpers after
     * publishing it (Dekker with {@link WorkerThread#park}). Workers outside a small wave may stay parked without
     * making its caller start a fan-out.
     */
    private final AtomicLongArray parkedBits;

    /** Most helpers any wave used since {@link #tickStarted}; caller-thread only. */
    private int tickPeakHelpers;

    private int lastCallerUnparks;
    private boolean lastFanOut;

    /** On the park path only; null in production. */
    private volatile @Nullable ParkHook parkHook;

    public WorkerPool(int threads) {
        this(threads, SpinPolicy.fromSystemProperties(), CALLER_WAKES);
    }

    WorkerPool(int threads, SpinPolicy spin, int callerWakes) {
        this.spin = spin;
        this.callerWakes = callerWakes;
        this.workers = new WorkerThread[Math.max(1, threads)];
        for (int i = 0; i < this.workers.length; i++) {
            this.workers[i] = new WorkerThread(this, i);
        }
        this.parkedBits = new AtomicLongArray(Math.ceilDiv(this.workers.length, Long.SIZE));
        for (WorkerThread worker : this.workers) {
            worker.start();
        }
    }

    public int workerCount() {
        return this.workers.length;
    }

    /** Idle-worker behaviour in effect. */
    public IdleWorkers idleWorkers() {
        return this.spin.mode();
    }

    /**
     * After {@link #tickEnded}: how long before the next tick the server thread should spin ({@link ServerSpin#arm}).
     */
    public long serverSpinNanos() {
        return this.spin.serverWindowNanos();
    }

    /**
     * The latest published wave's progress, for the watchdog crash report; any thread may call it, and it reads
     * counters only. Waves that run inline on their caller are never published.
     */
    String latestWaveProgress() {
        WorkBatch batch = this.current.get();
        return batch != null ? batch.progress() : "no parallel wave yet";
    }

    /** {@link #runWave(Collection, LongConsumer, int, WaveHomes)} in list order, on every worker. */
    public long runWave(Collection<? extends Runnable> tasks) {
        return this.runWave(tasks, null, Integer.MAX_VALUE, null);
    }

    /**
     * Runs every task and blocks until all have finished (a full barrier). A single-task wave runs inline. Interruption
     * does not cancel a wave: the caller waits for all tasks, then restores its interrupt flag. Do not change
     * {@code tasks} until this returns; only one thread may run waves at a time.
     *
     * <p>One claim takes several tasks when they greatly outnumber the participants, which makes many cheap tasks
     * cheaper.
     *
     * @param callerWait hears the caller's tail-wait time, or null
     * @param maxParticipants threads that may run tasks, the caller included; 1 runs the wave inline
     * @param homes where each task belongs, or null to claim tasks in list order; read before this returns only, so the
     *              caller may reuse it afterwards
     * @return time participants spent claiming and running tasks, summed over participants
     */
    public long runWave(Collection<? extends Runnable> tasks, @Nullable LongConsumer callerWait, int maxParticipants,
                        @Nullable WaveHomes homes) {
        return this.runWave(tasks, callerWait, maxParticipants, homes, Integer.MAX_VALUE);
    }

    /**
     * As {@link #runWave(Collection, LongConsumer, int, WaveHomes)}, but a claim always takes one task, so that tasks
     * begin in list order.
     */
    public long runWaveSingly(Collection<? extends Runnable> tasks, @Nullable LongConsumer callerWait,
                              int maxParticipants, @Nullable WaveHomes homes) {
        return this.runWave(tasks, callerWait, maxParticipants, homes, 1);
    }

    private long runWave(Collection<? extends Runnable> tasks, @Nullable LongConsumer callerWait, int maxParticipants,
                         @Nullable WaveHomes homes, int mostPerClaim) {
        int count = tasks.size();
        if (count == 0) {
            return 0;
        }
        if (count == 1) {
            long start = System.nanoTime();
            tasks.iterator().next().run();
            return System.nanoTime() - start;
        }

        // Claims index the list directly; anything without cheap random access is copied first.
        List<? extends Runnable> indexed = tasks instanceof List<? extends Runnable> list
                && tasks instanceof RandomAccess
                ? list : new ArrayList<>(tasks);
        boolean rejected = this.closed;
        // At most as many participants as tasks, the caller included, and no more than asked for.
        int helpers = rejected ? 0 : Math.clamp(Math.min(count, maxParticipants) - 1, 0, this.workers.length);
        CurrentWave.Caller caller = helpers > 0 ? CurrentWave.caller() : null;
        WorkBatch batch = new WorkBatch(indexed, helpers, Thread.currentThread(), caller, homes, mostPerClaim);
        if (caller != null) {
            caller.parallelWaves++;
            this.tickPeakHelpers = Math.max(this.tickPeakHelpers, helpers);
            this.publish(batch);
        }

        Throwable failure = null;
        try {
            batch.participate(CALLER_SLOT);
            long waitStart = System.nanoTime();
            try {
                batch.awaitCompletion(Math.max(CALLER_SPIN_FLOOR_NANOS, this.spin.callerSpinNanos()));
            } finally {
                if (callerWait != null) {
                    callerWait.accept(System.nanoTime() - waitStart);
                }
            }
        } catch (Throwable t) {
            // Thrown once the after-wave tasks have run, as the primary failure.
            failure = t;
        }

        if (caller != null && --caller.parallelWaves == 0) {
            failure = caller.runAfterWave(failure);
        }
        if (failure != null) {
            throw unchecked(failure);
        }
        if (rejected) {
            throw new RejectedExecutionException("Vanadium worker pool is closed");
        }
        return batch.busyNanos();
    }

    /** To throw {@code failure} as it is: a task's checked exception gets this far although no signature names it. */
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T unchecked(Throwable failure) throws T {
        throw (T) failure;
    }

    /**
     * Publishes {@code batch}, then starts its wake-up if one of its helpers may be parked. Dekker with
     * {@link WorkerThread#park}: a worker sets its bit in {@link #parkedBits} before its last look at {@link #current},
     * and the bits are read here after publishing, so a helper whose bit is clear will see the batch without being
     * woken.
     */
    private void publish(WorkBatch batch) {
        // Unlimited caller wakes is the serial loop the fan-out replaced, kept for comparison in benchmarks.
        boolean fanOut = this.callerWakes != Integer.MAX_VALUE;
        // Only a hint, read before publishing: it lets spinning helpers, which see the batch first, help wake from the
        // start. The read after publishing decides.
        if (fanOut && this.anyParked(batch.helpers())) {
            batch.startWaking();
        }
        this.current.set(batch);
        if (!this.anyParked(batch.helpers())) {
            this.lastFanOut = false;
            this.lastCallerUnparks = 0;
            return;
        }

        if (fanOut) {
            batch.startWaking();
        }
        this.lastFanOut = true;
        this.lastCallerUnparks = batch.wake(this.workers, this.callerWakes);
    }

    /** Whether any of the first {@code helpers} workers has announced a park. */
    private boolean anyParked(int helpers) {
        int word = 0;
        for (int remaining = helpers; remaining > 0; remaining -= Long.SIZE) {
            long mask = remaining >= Long.SIZE ? -1L : (1L << remaining) - 1;
            if ((this.parkedBits.get(word) & mask) != 0) {
                return true;
            }

            word++;
        }
        return false;
    }

    /**
     * Server thread, at the start of a tick: workers may spin between waves again, and the workers the last tick used
     * are woken now (fanning out as for a wave), so they spin by the time the first wave arrives instead of being woken
     * by it.
     */
    public void tickStarted() {
        this.spin.tickStarted();
        int peak = this.tickPeakHelpers;
        this.tickPeakHelpers = 0;
        if (peak > 0 && !this.closed && CurrentWave.caller().parallelWaves == 0) {
            this.publish(WorkBatch.wakeUp(peak));
        }
    }

    /**
     * Server thread, at the end of a tick: {@code nanosUntilNextTick} is how long the server will sleep before the next
     * one (zero or less when it is behind). With slack, idle workers park at once, except in {@link IdleWorkers#HOT},
     * where they spin until just after it is due. A tick that ran nothing in parallel (an idle or frozen server) keeps
     * nobody spinning. Under pressure (sprinting, or the next tick due within the long spin) workers keep their long
     * spin budget across the gap ({@link SpinPolicy.Gap#PRESSURE}).
     */
    public void tickEnded(long nanosUntilNextTick, boolean sprinting) {
        this.spin.tickEnded(nanosUntilNextTick, sprinting, HOT_GRACE_NANOS, this.tickPeakHelpers > 0);
    }

    /** Server thread: idle-worker behaviour chosen by configuration, applied from the next tick event. */
    public void configureIdle(IdleWorkers mode) {
        this.spin.configure(mode);
    }

    /** Called after the last wave; finishes late helpers and releases the pool's threads. */
    @Override
    public void close() {
        this.closed = true;
        for (WorkerThread worker : this.workers) {
            LockSupport.unpark(worker);
        }

        boolean interrupted = false;
        for (WorkerThread worker : this.workers) {
            if (worker == Thread.currentThread()) {
                continue;
            }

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

    /** For tests: unparks the caller itself issued for its last published batch; caller-thread only. */
    int lastCallerUnparks() {
        return this.lastCallerUnparks;
    }

    /** For tests: whether the last published batch started a fan-out; caller-thread only. */
    boolean lastFanOut() {
        return this.lastFanOut;
    }

    /**
     * For tests: whether {@code worker} is parked. One that has only announced its park may still see a new batch and
     * stay awake.
     */
    boolean isParked(int worker) {
        return this.workers[worker].parked && this.workers[worker].getState() == Thread.State.WAITING;
    }

    /** For tests. */
    void setParkHook(@Nullable ParkHook parkHook) {
        this.parkHook = parkHook;
    }
}
