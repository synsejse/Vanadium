package com.synsenetwork.vanadium.navigation;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.jspecify.annotations.Nullable;

/**
 * Implemented by {@code PathNavigationRegion}: its chunks, null instead of vanilla's new {@code EmptyLevelChunk} where
 * one is missing, and its level's height.
 */
public interface PathNavigationRegionAccess {
    @Nullable ChunkAccess vanadium$getChunkOrNull(int chunkX, int chunkZ);

    int vanadium$minY();

    int vanadium$maxY();

    int vanadium$minSectionY();
}
