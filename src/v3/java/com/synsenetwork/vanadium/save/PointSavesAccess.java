package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;

/** What {@link ChunkCopies} needs of a level's points of interest. Server thread. */
public interface PointSavesAccess {
    /**
     * Copies all chunks that have changed or are incomplete, and has the copies written in the background. One that
     * fails doesn't keep the others from that.
     */
    void vanadium$writeAll();

    /**
     * The packed positions of chunks that could not be copied when they were last tried, or only without a section that
     * could not be encoded. Also of those that have left the world since.
     */
    LongSet vanadium$incomplete();

    SimpleRegionStorage vanadium$files();
}
