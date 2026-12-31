package com.synsenetwork.vanadium.tick;

import com.synsenetwork.vanadium.config.DeveloperProperties;

/**
 * How long idle workers spin before parking, from the server's tick events. Spinning costs a core per worker; parking
 * costs a wake-up (hundreds of microseconds on a VM) when the next wave comes, and a core left idle for the rest of a
 * 50 ms tick comes back slow.
 * <ul>
 * <li>Under pressure (sprinting, or the last tick ended less than {@link #longNanos} before the next was due), workers
 * spin {@link #longNanos} through every gap, including the one between ticks: throughput is what matters, and the next
 * wave is close.
 * <li>With slack, workers spin {@link #shortNanos} between waves of a tick ({@link #hotNanos} in
 * {@link IdleWorkers#HOT}). When the tick ends they park at once, or in {@link IdleWorkers#HOT} once the next one
 * should have started.
 * </ul>
 *
 * <p>Without tick events (tests, benchmarks, before the first tick) workers spin {@link #longNanos}. Events come from
 * the server thread; workers only read {@link #workerSpinNanos} and {@link #spinUntil}.
 */
final class WorkerSpin {
    /** Idle spin under pressure: two milliseconds covers inter-wave gaps on the Xeon VM. */
    private static final long LONG_SPIN_NANOS = 2_000_000;

    /**
     * Idle spin between waves of a tick with slack ({@code vanadium.workerSlackSpinMicros}): covers the usual serial
     * gaps, not long serial phases.
     */
    private static final long SHORT_SPIN_MICROS = 500;

    /** Idle spin between waves in {@link IdleWorkers#HOT}: longer than any normal serial phase of a tick. */
    private static final long HOT_SPIN_NANOS = 50_000_000;

    /**
     * How long past the due time {@link IdleWorkers#HOT} workers keep spinning for a tick that has not started: the
     * server thread's own wake-up and packet handling come first. A tick that starts later wakes them.
     */
    private static final long HOT_GRACE_NANOS = 1_000_000;

    /**
     * Caller spin for a wave's tail under pressure ({@code vanadium.callerPressureSpinMicros}): well past a combat
     * tick's tail, which is one long entity tick (1 to 2.5 ms on average in a 600-mob fight at 36 to 48 workers, one
     * villager's path search; measured for 2d4cc99 on 2026-11-14), so the caller parks only for waves that run long.
     */
    private static final long CALLER_PRESSURE_SPIN_MICROS = 10_000;

    /** The two overrides accept none to a second. */
    private static final long MAX_SPIN_OVERRIDE_MICROS = 1_000_000;

    /** Read once per JVM; an invalid value warns and keeps the default. */
    private static final long SLACK_SPIN_NANOS = 1_000 * DeveloperProperties.integer(
            "vanadium.workerSlackSpinMicros", SHORT_SPIN_MICROS, 0, MAX_SPIN_OVERRIDE_MICROS);

    private static final long CALLER_PRESSURE_SPIN_NANOS = 1_000 * DeveloperProperties.integer(
            "vanadium.callerPressureSpinMicros", CALLER_PRESSURE_SPIN_MICROS, 0, MAX_SPIN_OVERRIDE_MICROS);

    private final long longNanos;
    private final long shortNanos;
    private final long hotNanos;

    /** How long a wave's caller spins for its tail under pressure; see {@link #callerSpinNanos}. */
    private final long callerPressureNanos;

    private IdleWorkers mode = IdleWorkers.LEAN;
    private boolean inTick = true;

    /** Whether the last tick ended with the next one due soon (see the class comment), or the server was sprinting. */
    private boolean underPressure = true;
    private volatile long workerSpinNanos;
    private long callerSpinNanos;
    private volatile long spinUntil = System.nanoTime();
    private boolean serverSpins;

    WorkerSpin(long longNanos, long shortNanos) {
        this(longNanos, shortNanos, HOT_SPIN_NANOS, CALLER_PRESSURE_SPIN_NANOS);
    }

    WorkerSpin(long longNanos, long shortNanos, long hotNanos, long callerPressureNanos) {
        this.longNanos = longNanos;
        this.shortNanos = shortNanos;
        this.hotNanos = hotNanos;
        this.callerPressureNanos = callerPressureNanos;
        this.workerSpinNanos = longNanos;
        this.callerSpinNanos = Math.max(longNanos, callerPressureNanos);
    }

    /**
     * The production policy: {@code vanadium.workerSlackSpinMicros} sets the short spin and
     * {@code vanadium.callerPressureSpinMicros} the caller's under pressure; everything else is fixed.
     */
    static WorkerSpin fromSystemProperties() {
        return new WorkerSpin(LONG_SPIN_NANOS, SLACK_SPIN_NANOS);
    }

    long workerSpinNanos() {
        return this.workerSpinNanos;
    }

    /**
     * How long a wave's caller (the server thread) spins for the wave's tail before parking. Its wake-up delays the
     * tick itself, not only a later wave, and it waits on its own processor; so under pressure (and without tick
     * events) it spins through tails of up to {@link #callerPressureNanos}: a combat tick's tail is one long entity
     * tick, often longer than a worker's budget. With slack it spins as long as an idle worker would. Read by the
     * caller.
     */
    long callerSpinNanos() {
        return this.callerSpinNanos;
    }

    /**
     * {@link System#nanoTime} until which idle workers keep spinning whatever {@link #workerSpinNanos} says: set in
     * {@link IdleWorkers#HOT} by {@link #tickEnded} to just past the next tick, and back to the present when workers
     * are to park.
     */
    long spinUntil() {
        return this.spinUntil;
    }

    /**
     * Set by {@link #tickEnded}: whether the server thread spins until the next tick instead of sleeping
     * ({@link ServerSpin}). It does in {@link IdleWorkers#BALANCED} and {@link IdleWorkers#HOT} after a tick that ran
     * something in parallel, and then through the whole wait: spinning only for the last 1 or 5 ms measured no faster
     * than sleeping (docs/src/content/docs/performance.mdx).
     */
    boolean serverSpins() {
        return this.serverSpins;
    }

    /** Applies {@code mode} from the next tick event. */
    void configure(IdleWorkers mode) {
        this.mode = mode;
    }

    void tickStarted() {
        this.inTick = true;
        this.update();
    }

    /** Without parallel work in the tick ({@code ranParallel} false) nobody spins through the gap. */
    void tickEnded(long nanosUntilNextTick, boolean sprinting, boolean ranParallel) {
        this.inTick = false;
        this.underPressure = sprinting || nanosUntilNextTick < this.longNanos;
        this.serverSpins = ranParallel && this.mode != IdleWorkers.LEAN;
        if (!this.underPressure) {
            long spin = this.mode == IdleWorkers.HOT && ranParallel ? nanosUntilNextTick + HOT_GRACE_NANOS : 0;
            // Before the spin budget drops, so that no worker parks in between. 0 ends what is left of the grace period
            // of the last gap.
            this.spinUntil = System.nanoTime() + spin;
        }
        this.update();
    }

    private void update() {
        if (this.mode == IdleWorkers.HOT) {
            this.workerSpinNanos = this.inTick || this.underPressure ? Math.max(this.hotNanos, this.longNanos) : 0;
        } else if (this.underPressure) {
            this.workerSpinNanos = this.longNanos;
        } else {
            this.workerSpinNanos = this.inTick ? this.shortNanos : 0;
        }
        this.callerSpinNanos = this.underPressure
                ? Math.max(this.workerSpinNanos, this.callerPressureNanos) : this.workerSpinNanos;
    }
}
