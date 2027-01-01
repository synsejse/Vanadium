package com.synsenetwork.vanadium.tick;

/**
 * Spinning of the server thread through its wait for the next tick. On the Xeon VM a server that sleeps through most of
 * each 50 ms has at times run its ticks at half speed; spinning keeps one core busy instead.
 *
 * <p>{@link #arm} is called at the end of a tick, for the wait right after it; the wait mixin only spins while the wait
 * is for exactly that tick, so a wait no tick event preceded (a server paused when empty, startup, shutdown) never
 * spins. Spinning happens in {@link #SLICE_NANOS} slices and the wait loop around them keeps polling tasks between
 * slices, as vanilla's own waits do every 100 µs. Server thread only.
 */
public final class ServerSpin {
    private static final long SLICE_NANOS = 50_000;

    private boolean armed;

    /** The due time of the tick to spin before. */
    private long armedFor;

    /** Spins through the wait for the tick due at {@code nextTickNanos}. */
    public void arm(long nextTickNanos) {
        this.armed = true;
        this.armedFor = nextTickNanos;
    }

    /** Sleeps through the next wait, as vanilla does. */
    public void disarm() {
        this.armed = false;
    }

    /** For tests. */
    public boolean isArmed() {
        return this.armed;
    }

    /**
     * Called instead of parking while waiting for the tick due at {@code nextTickNanos}, at {@code now}: true when it
     * spun one slice (the caller then returns to its task loop), false when the caller should park as usual.
     */
    public boolean spin(long nextTickNanos, long now) {
        if (!this.armed || this.armedFor != nextTickNanos) {
            return false;
        }

        long end = System.nanoTime() + Math.min(nextTickNanos - now, SLICE_NANOS);
        while (end - System.nanoTime() > 0) {
            Thread.onSpinWait();
        }
        return true;
    }
}
