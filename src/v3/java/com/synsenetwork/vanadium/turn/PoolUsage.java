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
    /** By priority, the turns that began on another worker than their owner's home. */
    private final long[] awayTurns;
    /** By priority and {@link DelayBuckets}, the turns that began. */
    private final long[][] delays;

    PoolUsage(long nanos, long[] busyNanos, long[] turns, long[] awayTurns, long[][] delays) {
        this.nanos = Math.max(1, nanos);
        this.busyNanos = busyNanos;
        this.turns = turns;
        this.awayTurns = awayTurns;
        this.delays = delays;
    }

    /** What was added after an earlier one of the same pool. */
    public PoolUsage since(PoolUsage earlier) {
        long nanos = Math.max(1, this.nanos - earlier.nanos);
        long[] busyNanos = new long[this.busyNanos.length];
        for (int i = 0; i < busyNanos.length; i++) {
            // A turn that ended while it was read can be missing from one of the two.
            busyNanos[i] = Math.clamp(this.busyNanos[i] - earlier.busyNanos[i], 0, nanos);
        }
        long[][] delays = new long[this.delays.length][];
        for (int i = 0; i < delays.length; i++) {
            delays[i] = difference(this.delays[i], earlier.delays[i]);
        }
        return new PoolUsage(nanos, busyNanos, difference(this.turns, earlier.turns),
                difference(this.awayTurns, earlier.awayTurns), delays);
    }

    private static long[] difference(long[] counts, long[] earlier) {
        long[] difference = new long[counts.length];
        for (int i = 0; i < difference.length; i++) {
            difference[i] = counts[i] - earlier[i];
        }
        return difference;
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

    /** How many turns of a priority have begun, with those that have not ended. */
    public long begunTurns(TurnPriority priority) {
        long begun = 0;
        for (long count : this.delays[priority.ordinal()]) {
            begun += count;
        }
        return begun;
    }

    /** Which share of the turns of a priority began on another worker than their owner's home; 0 if none began. */
    public double awayShare(TurnPriority priority) {
        long begun = this.begunTurns(priority);
        // A turn that began while it was read can be missing from one of the two.
        return begun == 0 ? 0 : Math.clamp((double) this.awayTurns[priority.ordinal()] / begun, 0, 1);
    }

    /**
     * How long the owners of a priority waited at most before this share of the turns that began: 0.5 for the median,
     * 1 for the longest wait. In nanoseconds, up to an eighth too high, and 0 if no turn began. The wait begins when
     * the owner becomes ready, which for signals during its turn is the end of that turn. Owners that still wait are
     * missing: see {@link TurnPool#longestWaiting}.
     */
    public long delayQuantile(TurnPriority priority, double share) {
        if (!(share > 0 && share <= 1)) {
            throw new IllegalArgumentException("a share must be above 0 and at most 1, not " + share);
        }

        long wanted = (long) Math.ceil(share * this.begunTurns(priority));
        long[] counts = this.delays[priority.ordinal()];
        long seen = 0;
        for (int i = 0; i < counts.length; i++) {
            seen += counts[i];
            if (counts[i] > 0 && seen >= wanted) {
                return DelayBuckets.last(i);
            }
        }
        return 0;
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
