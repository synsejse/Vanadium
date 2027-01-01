package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The blocks that have begun or ceased to shine, and whose light nobody has begun to solve. A block that changes again
 * is in here once. One thread at a time.
 */
final class LightEdits {
    /** Packed blocks by packed chunk, in the order in which the chunks got their first. */
    private final Long2ObjectLinkedOpenHashMap<LongSet> blocks = new Long2ObjectLinkedOpenHashMap<>();

    boolean isEmpty() {
        return this.blocks.isEmpty();
    }

    void add(BlockPos pos) {
        long chunk = ChunkPos.pack(pos);
        LongSet inChunk = this.blocks.get(chunk);
        if (inChunk == null) {
            inChunk = new LongOpenHashSet();
            this.blocks.put(chunk, inChunk);
        }
        inChunk.add(pos.asLong());
    }

    /** All of them, where no two clusters are within reach of each other. They stay in here. */
    List<LightCluster> clusters() {
        List<LightCluster> clusters = new ArrayList<>();
        LongSet seen = new LongOpenHashSet();
        LongArrayFIFOQueue open = new LongArrayFIFOQueue();
        for (long first : this.blocks.keySet()) {
            if (!seen.add(first)) {
                continue;
            }

            LongSet chunks = new LongOpenHashSet();
            open.enqueue(first);
            while (!open.isEmpty()) {
                long chunk = open.dequeueLong();
                chunks.add(chunk);
                for (long neighbour : this.chunksNear(chunk)) {
                    if (seen.add(neighbour)) {
                        open.enqueue(neighbour);
                    }
                }
            }
            clusters.add(this.cluster(chunks));
        }
        return clusters;
    }

    /** Those within reach of a chunk, or null if there are none. They are in one cluster, however far apart. */
    @Nullable LightCluster near(long chunk) {
        LongSet chunks = this.chunksNear(chunk);
        return chunks.isEmpty() ? null : this.cluster(chunks);
    }

    void remove(LightCluster cluster) {
        for (long chunk : cluster.chunks()) {
            this.blocks.remove(chunk);
        }
    }

    /** The chunks with blocks in here that are within reach of a chunk, that one included. */
    private LongSet chunksNear(long chunk) {
        LongSet chunks = new LongOpenHashSet();
        for (int x = -LightCluster.REACH; x <= LightCluster.REACH; x++) {
            for (int z = -LightCluster.REACH; z <= LightCluster.REACH; z++) {
                long neighbour = ChunkPos.pack(ChunkPos.getX(chunk) + x, ChunkPos.getZ(chunk) + z);
                if (this.blocks.containsKey(neighbour)) {
                    chunks.add(neighbour);
                }
            }
        }
        return chunks;
    }

    private LightCluster cluster(LongSet chunks) {
        LongArrayList inChunks = new LongArrayList();
        for (long chunk : chunks) {
            inChunks.addAll(this.blocks.get(chunk));
        }
        return LightCluster.of(inChunks.toLongArray(), chunks);
    }
}
