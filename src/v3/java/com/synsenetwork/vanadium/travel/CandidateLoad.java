package com.synsenetwork.vanadium.travel;

import java.util.concurrent.CompletableFuture;

/** The chunks of one place at which a {@link SpawnSearch} looks. They stay until it lets go of them. Server thread. */
public interface CandidateLoad extends AutoCloseable {
    /** Done once all chunks are there. Fails if one of them can't be loaded. */
    CompletableFuture<?> loaded();

    /** Keeps the place for another tick, in which whoever wanted it can ask for its chunks. */
    void leaveForTick();

    /** Lets go of the chunks, whether they are there or not. Calling it again does nothing. */
    @Override
    void close();
}
