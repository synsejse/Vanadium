package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongHeapPriorityQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.Future;

/**
 * Vanilla's {@code PoiManager.findClosestWithType} without its wait for the disk. The records are read a few chunks
 * ahead, and looked at in vanilla's order as soon as they are there, because the first of several at the same distance
 * is the one that counts.
 *
 * <p>The world goes on meanwhile. So it keeps every place that it has found, and at the end takes the nearest one that
 * is still there. One that is added in a chunk after its turn is not found. Server thread.
 */
final class PoiScan implements LocateSearch {
    /** Vanilla's for {@code /locate poi}, in blocks. */
    static final int RADIUS = 256;

    /** In chunks. Vanilla also looks at one chunk more in each direction. */
    private static final int CHUNK_RADIUS = SectionPos.blockToSectionCoord(RADIUS) + 1;

    /** How many chunks are read ahead. Chosen, not measured. */
    static final int MAX_READS = 32;

    /** How many chunks are looked at in one visit. Chosen, not measured. */
    static final int MAX_CHUNKS = 32;

    /** Of a place's number in {@link #nearest}, below its distance. */
    private static final int INDEX_BITS = 40;

    private record Read(ChunkPos chunk, Future<?> result) {
    }

    private final PoiRecords records;
    private final BlockPos origin;

    /** Those that nobody has asked for yet, in vanilla's order. */
    private final Iterator<ChunkPos> chunks;

    /** Oldest first. */
    private final ArrayDeque<Read> reads = new ArrayDeque<>();

    /** Packed, in the order in which vanilla would have come to them. */
    private final LongArrayList places = new LongArrayList();

    /** The square of a place's distance in blocks, and then its index in {@link #places}. */
    private final LongHeapPriorityQueue nearest = new LongHeapPriorityQueue();
    private @Nullable Pair<BlockPos, Holder<PoiType>> found;

    PoiScan(PoiRecords records, BlockPos origin) {
        this.records = records;
        this.origin = origin;
        this.chunks = ChunkPos.rangeClosed(ChunkPos.containing(origin), CHUNK_RADIUS).iterator();
    }

    @Override
    public boolean advance() {
        for (int i = 0; i < MAX_CHUNKS; i++) {
            while (this.reads.size() < MAX_READS && this.chunks.hasNext()) {
                ChunkPos chunk = this.chunks.next();
                this.reads.add(new Read(chunk, this.records.read(chunk)));
            }

            Read read = this.reads.peek();
            if (read == null) {
                this.choose();
                return true;
            }
            if (!read.result.isDone()) {
                return false;
            }
            this.reads.remove();
            this.records.forEach(read.chunk, this::note);
        }
        return false;
    }

    private void note(BlockPos pos) {
        long distance = (long) pos.distSqr(this.origin);
        if (distance <= RADIUS * RADIUS) {
            this.nearest.enqueue(distance << INDEX_BITS | this.places.size());
            this.places.add(pos.asLong());
        }
    }

    private void choose() {
        while (this.found == null && !this.nearest.isEmpty()) {
            int index = (int) (this.nearest.dequeueLong() & (1L << INDEX_BITS) - 1);
            BlockPos pos = BlockPos.of(this.places.getLong(index));
            Holder<PoiType> type = this.records.at(pos);
            if (type != null) {
                this.found = Pair.of(pos, type);
            }
        }
    }

    @Override
    public @Nullable Pair<BlockPos, Holder<PoiType>> found() {
        return this.found;
    }

    /** The manager takes in what is still being read, as for a chunk whose load was cancelled. */
    @Override
    public void close() {
        this.reads.clear();
    }
}
