package com.synsenetwork.vanadium.tick;

/** How many of a stage's tasks fit into the time it has, judging by how fast they ran lately. Server thread only. */
public final class TaskPace {
    private static final double FIRST_GUESS_NANOS = 2_000;

    /** High: a flood's tasks differ from the few that ran before it, and only the first waves are misjudged. */
    private static final double SMOOTHING = 0.5;

    private final int least;

    /** Wall time per task with all threads at work. */
    private double nanosPerTask = FIRST_GUESS_NANOS;

    /**
     * @param least tasks that always fit; waves of fewer teach nothing, since their fixed cost would pass for slow
     *              tasks
     */
    public TaskPace(int least) {
        this.least = least;
    }

    /** How many tasks fit into {@code nanos}, {@link Long#MAX_VALUE} for as long as it takes. */
    public int fit(long nanos) {
        if (nanos == Long.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return Math.max(this.least, (int) (nanos / this.nanosPerTask));
    }

    public void ran(int tasks, long nanos) {
        if (tasks >= this.least) {
            this.nanosPerTask += ((double) nanos / tasks - this.nanosPerTask) * SMOOTHING;
        }
    }
}
