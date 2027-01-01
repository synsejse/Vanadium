package com.synsenetwork.vanadium.streaming;

import org.jspecify.annotations.Nullable;

/**
 * A loaded chunk's {@link LevelChunkStream}. It goes with the chunk, so one that is loaded again at the same position
 * never gets what was encoded for the chunk before it. Server thread.
 */
public interface StreamingChunkAccess {
    /** Null until a player needs the chunk. */
    @Nullable LevelChunkStream vanadium$stream();

    void vanadium$setStream(LevelChunkStream stream);
}
