package com.synsenetwork.vanadium.tick;

/**
 * Where a wave's tasks belong, so that each participant runs the same tasks from wave to wave and their data stays in
 * its core's caches ({@link WorkerPool#runWave}). The task list is cut into {@link #phases} runs, each into
 * {@link #homes} cells: cell (phase, home) holds the tasks from {@link #starts}[phase * homes + home] until the next
 * start. Home h belongs to participant slot h mod p of a wave with p participants (the caller is slot 0, worker i slot
 * i + 1): with homes = workers + 1 and every worker in the wave, each slot owns one home, and a wave with fewer
 * participants moves only some homes to another owner.
 *
 * <p>Participants claim phase by phase: their own homes' cells from the front, then other homes' cells of the same
 * phase from the end, nearest home first. Order within a phase is otherwise free.
 *
 * <p>Owned by the wave's caller; {@link WorkerPool#runWave} copies it before publishing the wave.
 */
public final class WaveHomes {
    private int homes;
    private int phases;

    /** Cell starts, phase-major, then the list's end: phases * homes + 1 used. */
    private int[] starts;

    public WaveHomes(int homes) {
        this.homes = homes;
        this.starts = new int[homes + 1];
    }

    public int homes() {
        return this.homes;
    }

    public int phases() {
        return this.phases;
    }

    /** The first task of cell phase * homes + home; the one after the last cell is the list's end. */
    public int start(int cell) {
        return this.starts[cell];
    }

    /** Starts a layout of {@code phases} phases over {@code homes} homes; then {@link #set} every start and the end. */
    public void reset(int phases, int homes) {
        if (phases < 0 || homes < 1) {
            throw new IllegalArgumentException("a layout has phases and at least 1 home, not " + phases + " and "
                    + homes);
        }

        this.phases = phases;
        this.homes = homes;
        if (this.starts.length < phases * homes + 1) {
            this.starts = new int[phases * homes + 1];
        }
    }

    /** The first task of (phase, home), or with phase = the layout's phases and home 0, the list's end. */
    public void set(int phase, int home, int start) {
        this.starts[phase * this.homes + home] = start;
    }
}
