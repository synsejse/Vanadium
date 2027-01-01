package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.ChunkPos;

/**
 * Changed blocks whose light has to be solved together, because it may overlap.
 *
 * @param blocks the packed positions, each once
 * @param chunks the packed positions of the chunks that they are in
 * @param near   those chunks and all within {@value #REACH} chunks of them. Light gets no further than a chunk, and
 *               the light there depends on the blocks of one more
 */
record LightCluster(long[] blocks, LongSet chunks, LongSet near) {
    /** In chunks along x or z. Blocks that are further apart have nothing to do with each other's light. */
    static final int REACH = 2;

    static LightCluster of(long[] blocks, LongSet chunks) {
        LongSet near = new LongOpenHashSet();
        for (long chunk : chunks) {
            for (int x = -REACH; x <= REACH; x++) {
                for (int z = -REACH; z <= REACH; z++) {
                    near.add(ChunkPos.pack(ChunkPos.getX(chunk) + x, ChunkPos.getZ(chunk) + z));
                }
            }
        }
        return new LightCluster(blocks, chunks, near);
    }
}
