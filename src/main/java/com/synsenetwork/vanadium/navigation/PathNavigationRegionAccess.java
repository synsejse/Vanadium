package com.synsenetwork.vanadium.navigation;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.jspecify.annotations.Nullable;

/**
 * Direct primitive-coordinate chunk and block reads on {@code PathNavigationRegion}, without allocating
 * {@code EmptyLevelChunk} or {@code BlockPos}.
 */
public interface PathNavigationRegionAccess {
    @Nullable ChunkAccess vanadium$getChunkOrNull(int chunkX, int chunkZ);

    int vanadium$minY();

    int vanadium$maxY();

    int vanadium$minSectionY();
}
