package com.synsenetwork.vanadium.tick;

/**
 * Spinning of the server thread for the last part of its wait for the next tick, or all of it. On the Xeon VM a server
 * that sleeps through most of each 50 ms has at times run its ticks at half speed; spinning keeps one core busy for the
 * window instead.
 *
 * <p>{@link #arm} is called at the end of a tick, for the wait right after it; the wait mixin only spins while the wait
 * is for exactly that tick, so a wait no tick event preceded (a server paused when empty, startup, shutdown) never
 * spins. Spinning happens in {@link #SLICE_NANOS} slices and the wait loop around them keeps polling tasks between
 * slices, as vanilla's own waits do every 100 µs. Server thread only.
 */
public final class ServerSpin {
    private static final long SLICE_NANOS = 50_000;

    /** The due time of the tick to spin before. */
    private long armedFor;

    /** How long before that tick the spinning starts; 0 when disarmed. */
    private long windowNanos;

    /** Spins at most {@code windowNanos} before the tick due at {@code nextTickNanos}; zero disarms. */
    public void arm(long nextTickNanos, long windowNanos) {
        this.armedFor = nextTickNanos;
        this.windowNanos = Math.max(0, windowNanos);
    }

    /** How long the server thread would spin before the tick it is now waiting for; for status and tests. */
    public long armedWindowNanos() {
        return this.windowNanos;
    }

    /**
     * Called instead of parking while waiting for the tick due at {@code nextTickNanos}, at {@code now}: true when it
     * spun one slice (the caller then returns to its task loop), false when the caller should park as usual.
     */
    public boolean spin(long nextTickNanos, long now) {
        long remaining = nextTickNanos - now;
        if (!this.isArmedFor(nextTickNanos) || remaining > this.windowNanos) {
            return false;
        }

        if (remaining > 0) {
            long end = System.nanoTime() + Math.min(remaining, SLICE_NANOS);
            while (end - System.nanoTime() > 0) {
                Thread.onSpinWait();
            }
        }
        return true;
    }

    /** Shortens a park until the tick due at {@code nextTickNanos} so it ends where the spin window starts. */
    public long parkNanos(long nextTickNanos, long nanos) {
        return this.isArmedFor(nextTickNanos) ? Math.max(0, nanos - this.windowNanos) : nanos;
    }

    private boolean isArmedFor(long nextTickNanos) {
        return this.windowNanos > 0 && this.armedFor == nextTickNanos;
    }
}
