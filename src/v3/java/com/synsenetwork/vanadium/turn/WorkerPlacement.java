package com.synsenetwork.vanadium.turn;

/** Where the workers of a {@link TurnPool} run, for a server that doesn't leave that to the system. */
public interface WorkerPlacement {
    /** How many workers have a place. They are numbered from 0. */
    int workerCount();

    /** The NUMA node that a worker's place is on. The same whenever it is asked. */
    int node(int worker);

    /**
     * Moves the calling thread, which is this worker, to its place. Each worker calls it once, before its first turn,
     * and several do at the same time.
     *
     * @throws IllegalStateException if the thread does not run there afterwards. The pool doesn't start then
     */
    void enter(int worker);
}
