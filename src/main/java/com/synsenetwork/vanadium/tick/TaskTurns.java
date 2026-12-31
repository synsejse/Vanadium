package com.synsenetwork.vanadium.tick;

/**
 * Which of a stage's tasks run when not all fit into its time ({@link TaskPace}). The tasks sit on {@link #PLACES}
 * places, the first on the first and so on, round and round; the turn passes over the places from tick to tick. So each
 * task runs as often as the others, also when a few come or go, and those of one tick are spread over all of them.
 */
public final class TaskTurns {
    /** Few, so that a tick's tasks are close to its share of them even when there are only some hundred. */
    private static final int PLACES = 128;

    private final TaskPace pace;

    /** Where the turn has got to. */
    private double position;

    /** This tick's places: {@link #count} of them from {@code first}. */
    private int first;
    private int count = PLACES;
    private int offered;
    private int ran;

    /** @param least tasks that run in any case */
    public TaskTurns(int least) {
        this.pace = new TaskPace(least);
    }

    /** Starts a tick in which the stage has {@code nanos}, {@link Long#MAX_VALUE} for as long as it takes. */
    public void begin(long nanos) {
        int room = this.pace.fit(nanos);
        // As many tasks as in the last tick, it expects.
        if (room >= this.offered) {
            this.count = PLACES;
        } else {
            this.first = (int) this.position;
            this.position += PLACES * (double) room / this.offered;
            this.count = (int) this.position - this.first;
            if (this.position >= PLACES) {
                this.position -= PLACES;
            }
        }
        this.offered = 0;
        this.ran = 0;
    }

    /**
     * Whether the next task, offered in the same order in every tick, runs in this one. One that runs although it was
     * not its turn is {@link #added}.
     */
    public boolean next() {
        int place = this.offered++ % PLACES;
        if (Math.floorMod(place - this.first, PLACES) >= this.count) {
            return false;
        }

        this.ran++;
        return true;
    }

    public void added() {
        this.ran++;
    }

    /** The tasks that ran took {@code nanos}. */
    public void end(long nanos) {
        this.pace.ran(this.ran, nanos);
    }

    /** Tasks of the running tick that wait. */
    public int waiting() {
        return this.offered - this.ran;
    }
}
