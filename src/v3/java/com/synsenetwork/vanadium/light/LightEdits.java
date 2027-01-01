package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The blocks that have changed for the light, and whose light nobody has begun to solve. A block that changes again is
 * in here once. One thread at a time.
 */
final class LightEdits {
    /** Those of one chunk. */
    private static final class ChunkEdits {
        /** Packed. */
        private final LongSet blocks = new LongOpenHashSet();

        /** Those of them that let light through differently. */
        private final LongSet barriers = new LongOpenHashSet();

        /** By z, then x in the chunk: between which heights the lowest source of the sky has been. */
        private final Int2ObjectOpenHashMap<LightChange> columns = new Int2ObjectOpenHashMap<>();
    }

    /** By packed chunk, in the order in which the chunks got their first. */
    private final Long2ObjectLinkedOpenHashMap<ChunkEdits> chunks = new Long2ObjectLinkedOpenHashMap<>();

    boolean isEmpty() {
        return this.chunks.isEmpty();
    }

    /** A block that only shines differently. */
    void add(BlockPos pos) {
        this.inChunk(pos).blocks.add(pos.asLong());
    }

    /**
     * A block that lets light through differently.
     *
     * @param column from the lowest source of the sky before the change to the one after it, or null if that is the
     *               same
     */
    void addBarrier(BlockPos pos, @Nullable LightChange column) {
        ChunkEdits inChunk = this.inChunk(pos);
        inChunk.blocks.add(pos.asLong());
        inChunk.barriers.add(pos.asLong());
        if (column != null) {
            int index = SectionPos.sectionRelative(pos.getZ()) * SectionPos.SECTION_SIZE
                    + SectionPos.sectionRelative(pos.getX());
            LightChange before = inChunk.columns.get(index);
            inChunk.columns.put(index, before == null ? column : before.joined(column));
        }
    }

    private ChunkEdits inChunk(BlockPos pos) {
        long chunk = ChunkPos.pack(pos);
        ChunkEdits inChunk = this.chunks.get(chunk);
        if (inChunk == null) {
            inChunk = new ChunkEdits();
            this.chunks.put(chunk, inChunk);
        }
        return inChunk;
    }

    /** All of them, where no two clusters are within reach of each other. They stay in here. */
    List<LightCluster> clusters() {
        List<LightCluster> clusters = new ArrayList<>();
        LongSet seen = new LongOpenHashSet();
        LongArrayFIFOQueue open = new LongArrayFIFOQueue();
        for (long first : this.chunks.keySet()) {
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
            this.chunks.remove(chunk);
        }
    }

    /** The chunks with blocks in here that are within reach of a chunk, that one included. */
    private LongSet chunksNear(long chunk) {
        LongSet chunks = new LongOpenHashSet();
        for (int x = -LightCluster.REACH; x <= LightCluster.REACH; x++) {
            for (int z = -LightCluster.REACH; z <= LightCluster.REACH; z++) {
                long neighbour = ChunkPos.pack(ChunkPos.getX(chunk) + x, ChunkPos.getZ(chunk) + z);
                if (this.chunks.containsKey(neighbour)) {
                    chunks.add(neighbour);
                }
            }
        }
        return chunks;
    }

    private LightCluster cluster(LongSet chunks) {
        LongArrayList blocks = new LongArrayList();
        LongArrayList barriers = new LongArrayList();
        List<LightChange> columns = new ArrayList<>();
        for (long chunk : chunks) {
            ChunkEdits inChunk = this.chunks.get(chunk);
            blocks.addAll(inChunk.blocks);
            barriers.addAll(inChunk.barriers);
            columns.addAll(inChunk.columns.values());
        }
        return LightCluster.of(blocks.toLongArray(), barriers.toLongArray(), columns, chunks);
    }
}
