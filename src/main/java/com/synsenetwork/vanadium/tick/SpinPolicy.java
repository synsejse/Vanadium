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
 * {@link IdleWorkers#HOT}); when the tick ends, {@link #betweenTicks} says what the pool does until the next one.
 * </ul>
 *
 * <p>Without tick events (tests, benchmarks, before the first tick) workers spin {@link #longNanos}. Events come from
 * the server thread; workers only read {@link #workerSpinNanos} and {@link #spinUntil}.
 */
final class SpinPolicy {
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

    /** What the pool does at the end of a tick. */
    enum Gap {
        /** Under pressure: keep the spin budget, nothing more. */
        PRESSURE,

        /** Spin until just after the next tick is due. */
        SPIN_THROUGH,

        /** Park now; the next tick's start wakes them. */
        PARK,
    }

    private final long longNanos;
    private final long shortNanos;
    private final long hotNanos;

    /** How long a wave's caller spins for its tail under pressure; see {@link #callerSpinNanos}. */
    private final long callerPressureNanos;

    private IdleWorkers mode = IdleWorkers.BALANCED;
    private boolean inTick = true;
    private boolean underPressure = true;
    private Gap betweenTicks = Gap.PRESSURE;
    private volatile long workerSpinNanos;
    private long callerSpinNanos;
    private volatile long spinUntil = System.nanoTime();
    private long serverWindowNanos;

    SpinPolicy(long longNanos, long shortNanos) {
        this(longNanos, shortNanos, HOT_SPIN_NANOS, CALLER_PRESSURE_SPIN_NANOS);
    }

    SpinPolicy(long longNanos, long shortNanos, long hotNanos, long callerPressureNanos) {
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
    static SpinPolicy fromSystemProperties() {
        return new SpinPolicy(LONG_SPIN_NANOS, SLACK_SPIN_NANOS);
    }

    IdleWorkers mode() {
        return this.mode;
    }

    /** For tests. */
    boolean isInTick() {
        return this.inTick;
    }

    /**
     * Whether the last tick ended with the next one due soon (see the class comment), or the server was sprinting; for
     * tests.
     */
    boolean isUnderPressure() {
        return this.underPressure;
    }

    /** Set by {@link #tickEnded}: what the pool does until the next tick; for tests. */
    Gap betweenTicks() {
        return this.betweenTicks;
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
     * Set by {@link #tickEnded}: how long before the next tick the server thread spins instead of sleeping
     * ({@link ServerSpin}). {@link IdleWorkers#BALANCED} and {@link IdleWorkers#HOT} spin through the whole gap
     * ({@link Long#MAX_VALUE}): a 1 or 5 ms window measured no faster than none
     * (docs/src/content/docs/performance.mdx). Zero in {@link IdleWorkers#LEAN} and after a tick that ran nothing in
     * parallel.
     */
    long serverWindowNanos() {
        return this.serverWindowNanos;
    }

    /** Applies {@code mode} from the next tick event. */
    void configure(IdleWorkers mode) {
        this.mode = mode;
    }

    void tickStarted() {
        this.inTick = true;
        this.update();
    }

    /**
     * Decides {@link #betweenTicks}. Spinning through the gap is arranged before the spin budget drops, so no worker
     * parks in between; {@code graceNanos} is how long past the due time workers keep spinning for a late tick. Without
     * parallel work in the tick ({@code ranParallel} false) nobody spins through the gap.
     */
    void tickEnded(long nanosUntilNextTick, boolean sprinting, long graceNanos, boolean ranParallel) {
        this.inTick = false;
        this.underPressure = sprinting || nanosUntilNextTick < this.longNanos;
        this.serverWindowNanos = !ranParallel || this.mode == IdleWorkers.LEAN ? 0 : Long.MAX_VALUE;
        long now = System.nanoTime();
        if (this.underPressure) {
            this.betweenTicks = Gap.PRESSURE;
        } else if (this.mode == IdleWorkers.HOT && ranParallel) {
            this.betweenTicks = Gap.SPIN_THROUGH;
            this.spinUntil = now + nanosUntilNextTick + graceNanos;
        } else {
            this.betweenTicks = Gap.PARK;
            // A spin-through for a tick that ended within its grace period must not keep workers spinning.
            this.spinUntil = now;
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
