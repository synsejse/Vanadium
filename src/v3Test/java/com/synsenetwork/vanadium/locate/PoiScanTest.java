package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the server's, and the disk answers when a test says so. */
final class PoiScanTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final Holder<PoiType> LODESTONE =
            BuiltInRegistries.POINT_OF_INTEREST_TYPE.getOrThrow(PoiTypes.LODESTONE);

    /** Negative, and not at the edge of its chunk. */
    private static final BlockPos ORIGIN = new BlockPos(-3, 64, -21);

    /** Vanilla's 17 chunks in each direction. */
    private static final int CHUNKS = 35 * 35;

    private static final class SlowDisk implements PoiRecords {
        final Map<ChunkPos, CompletableFuture<Void>> reads = new LinkedHashMap<>();
        final Map<ChunkPos, List<BlockPos>> places = new HashMap<>();
        final Set<BlockPos> removed = new HashSet<>();
        final List<ChunkPos> visited = new ArrayList<>();

        void add(BlockPos pos) {
            this.places.computeIfAbsent(ChunkPos.containing(pos), _ -> new ArrayList<>()).add(pos);
        }

        long waiting() {
            return this.reads.values().stream().filter(read -> !read.isDone()).count();
        }

        void finishReads() {
            this.reads.values().forEach(read -> read.complete(null));
        }

        @Override
        public Future<?> read(ChunkPos chunk) {
            CompletableFuture<Void> read = new CompletableFuture<>();
            assertNull(this.reads.put(chunk, read), "a chunk was read twice");
            return read;
        }

        @Override
        public void forEach(ChunkPos chunk, Consumer<BlockPos> action) {
            CompletableFuture<Void> read = this.reads.get(chunk);
            assertTrue(read.isDone(), "the server thread would wait for the disk");
            read.join();
            this.visited.add(chunk);
            this.places.getOrDefault(chunk, List.of()).forEach(action);
        }

        @Override
        public @Nullable Holder<PoiType> at(BlockPos pos) {
            return this.removed.contains(pos) ? null : LODESTONE;
        }
    }

    private final SlowDisk disk = new SlowDisk();
    private final PoiScan scan = new PoiScan(this.disk, ORIGIN);

    private @Nullable Pair<BlockPos, Holder<PoiType>> finish() {
        for (int i = 0; i <= CHUNKS; i++) {
            this.disk.finishReads();
            if (this.scan.advance()) {
                return this.scan.found();
            }
        }
        throw new AssertionError("the scan does not end");
    }

    @Test
    void readsAFewChunksAheadAndNeverWaits() {
        assertFalse(this.scan.advance());
        assertEquals(PoiScan.MAX_READS, this.disk.waiting());
        assertFalse(this.scan.advance());
        assertEquals(PoiScan.MAX_READS, this.disk.waiting(), "a scan that waits has asked for more");

        // All but the first, which counts more if two places are equally far.
        List<CompletableFuture<Void>> reads = List.copyOf(this.disk.reads.values());
        reads.stream().skip(1).forEach(read -> read.complete(null));
        assertFalse(this.scan.advance());
        assertTrue(this.disk.visited.isEmpty(), "a chunk was looked at before an earlier one");

        reads.getFirst().complete(null);
        assertFalse(this.scan.advance());
        assertEquals(PoiScan.MAX_CHUNKS, this.disk.visited.size());
        assertTrue(this.disk.waiting() <= PoiScan.MAX_READS);
    }

    @Test
    void looksAtVanillasChunksInItsOrder() {
        assertNull(this.finish());
        assertEquals(ChunkPos.rangeClosed(ChunkPos.containing(ORIGIN), 17).toList(), this.disk.visited);
        assertEquals(CHUNKS, this.disk.visited.size());
    }

    @Test
    void takesTheFirstOfTheNearest() {
        this.disk.add(ORIGIN.offset(0, 0, 41));
        this.disk.add(ORIGIN.offset(40, 0, 0));
        this.disk.add(ORIGIN.offset(-40, 0, 0));
        // Further in a straight line, and nearer without the height.
        this.disk.add(ORIGIN.offset(1, 60, 0));
        assertEquals(Pair.of(ORIGIN.offset(-40, 0, 0), LODESTONE), this.finish());
    }

    @Test
    void endsAtVanillasRadius() {
        this.disk.add(ORIGIN.offset(PoiScan.RADIUS, 1, 0));
        this.disk.add(ORIGIN.offset(200, 0, 200));
        assertNull(this.finish());
    }

    @Test
    void reachesVanillasRadius() {
        this.disk.add(ORIGIN.offset(0, 0, -PoiScan.RADIUS));
        assertEquals(Pair.of(ORIGIN.offset(0, 0, -PoiScan.RADIUS), LODESTONE), this.finish());
    }

    /** It was there when the scan came to its chunk. */
    @Test
    void goesToTheNextIfTheNearestIsGone() {
        BlockPos nearest = ORIGIN.offset(2, 0, 0);
        BlockPos next = ORIGIN.offset(0, 0, 9);
        this.disk.add(nearest);
        this.disk.add(next);
        this.disk.removed.add(nearest);
        assertEquals(Pair.of(next, LODESTONE), this.finish());
    }

    /** Never as if the chunk had nothing. */
    @Test
    void failsWithARead() {
        assertFalse(this.scan.advance());
        this.disk.reads.values().iterator().next().completeExceptionally(new IllegalStateException("unreadable"));
        assertThrows(RuntimeException.class, this.scan::advance);
    }
}
