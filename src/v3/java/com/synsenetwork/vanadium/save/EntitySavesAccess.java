package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;

/** What {@link EntityCopies} needs of a level's entity manager. Chunks are packed positions. Server thread. */
public interface EntitySavesAccess {
    /** The caller's own set. */
    LongSet vanadium$chunksToSave();

    /**
     * Adds entities to the world that have been read by now: those of at least one chunk, if there are any.
     *
     * @param deadlineNanos of {@link System#nanoTime}, when the rest is for the next call
     */
    void vanadium$admitLoaded(long deadlineNanos);

    /**
     * Copies a chunk's entities and has the copy written in the background. Unloads them if the chunk is gone.
     *
     * <p>What it throws is why the chunk could not be copied. Its entities stay in memory then, also if it is gone.
     *
     * @return false if the chunk's saved entities have to be read first
     */
    boolean vanadium$save(long chunk);

    /** Whether the chunk's saved entities could not be read. Then {@link #vanadium$save} never gets to it. */
    boolean vanadium$isUnreadable(long chunk);

    SimpleRegionStorage vanadium$files();
}
