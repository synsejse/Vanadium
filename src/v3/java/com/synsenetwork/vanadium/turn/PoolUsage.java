package com.synsenetwork.vanadium.turn;

/**
 * What the workers of a {@link TurnPool} have done in some time, for reports: since the pool's start, or between two
 * of those. The workers go on while they are asked, so the numbers belong to slightly different moments. A turn's time
 * is what passed on the clock, also if the system gave its thread no processor.
 */
public final class PoolUsage {
    private static final double NANOS_PER_SECOND = 1e9;

    /** The time that this covers. */
    private final long nanos;
    /** By worker, its time in turns, with the one that had not ended. */
    private final long[] busyNanos;
    /** By priority, the turns that have ended. */
    private final long[] turns;

    PoolUsage(long nanos, long[] busyNanos, long[] turns) {
        this.nanos = Math.max(1, nanos);
        this.busyNanos = busyNanos;
        this.turns = turns;
    }

    /** What was added after an earlier one of the same pool. */
    public PoolUsage since(PoolUsage earlier) {
        long nanos = Math.max(1, this.nanos - earlier.nanos);
        long[] busyNanos = new long[this.busyNanos.length];
        for (int i = 0; i < busyNanos.length; i++) {
            // A turn that ended while it was read can be missing from one of the two.
            busyNanos[i] = Math.clamp(this.busyNanos[i] - earlier.busyNanos[i], 0, nanos);
        }
        long[] turns = new long[this.turns.length];
        for (int i = 0; i < turns.length; i++) {
            turns[i] = this.turns[i] - earlier.turns[i];
        }
        return new PoolUsage(nanos, busyNanos, turns);
    }

    public double seconds() {
        return this.nanos / NANOS_PER_SECOND;
    }

    /** How many turns of a priority have ended. */
    public long turns(TurnPriority priority) {
        return this.turns[priority.ordinal()];
    }

    public double turnsPerSecond(TurnPriority priority) {
        return this.turns(priority) / this.seconds();
    }

    /** How many workers were in a turn on average: 2.5 is as much as two and a half that never had a break. */
    public double averageBusyWorkers() {
        double busy = 0;
        for (long worker : this.busyNanos) {
            busy += worker;
        }
        return busy / this.nanos;
    }

    /** How many workers had any turn at all. */
    public int usedWorkers() {
        int used = 0;
        for (long worker : this.busyNanos) {
            if (worker > 0) {
                used++;
            }
        }
        return used;
    }
}
