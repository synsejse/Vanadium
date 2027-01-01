package com.synsenetwork.vanadium.structure;

/**
 * The one thread that runs the steps of a level's new chunks, for the steps of one chunk. This is no {@code Executor},
 * so that nobody can take it for one that runs any job on threads of its own: what it runs may use the live level.
 */
@FunctionalInterface
public interface ChunkDispatcher {
    /** Has the thread run the command later, in the order of the chunks' distance to players. Any thread. */
    void dispatch(Runnable command);
}
