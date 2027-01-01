package com.synsenetwork.vanadium.blending;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.storage.ChunkFiles;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagType;
import net.minecraft.nbt.visitors.SkipAll;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Searches end when a test says so, except for the one on real files. That Minecraft asks is for the live suite. */
@Timeout(60)
final class OldTerrainTest {
    /** Vanilla's, in chunks. */
    private static final int RANGE = 7;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** In the middle of a region each. */
    private static final ChunkPos NEAR = new ChunkPos(-16, -16);
    private static final ChunkPos FAR = new ChunkPos(80, 80);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** By region. A second one for the same region fails, unless a test has removed the first. */
    private final Map<ChunkPos, CompletableFuture<BitSet>> searches = new ConcurrentHashMap<>();
    private final OldTerrain terrain = new OldTerrain((regionX, regionZ) -> {
        CompletableFuture<BitSet> search = new CompletableFuture<>();
        if (this.searches.putIfAbsent(new ChunkPos(regionX, regionZ), search) != null) {
            throw new AssertionError("region " + regionX + " " + regionZ + " is searched twice");
        }
        return search;
    });

    /** What the worldgen thread would run next. Only this test's thread and those it waits for add to it. */
    private final Queue<Runnable> resumed = new ArrayDeque<>();
    private final AtomicInteger steps = new AtomicInteger();

    private CompletableFuture<Boolean> ask(ChunkPos pos) {
        return this.terrain.whenKnown(pos, RANGE, this.resumed::add, () -> {
            this.steps.incrementAndGet();
            return CompletableFuture.completedFuture(this.terrain.isAround(pos, RANGE));
        });
    }

    private void runResumed() {
        Runnable next;
        while ((next = this.resumed.poll()) != null) {
            next.run();
        }
    }

    private void finish(int regionX, int regionZ, int... oldChunks) {
        BitSet old = new BitSet();
        for (int index : oldChunks) {
            old.set(index);
        }
        this.searches.get(new ChunkPos(regionX, regionZ)).complete(old);
    }

    private static int index(int x, int z) {
        return z * ChunkPos.REGION_SIZE + x;
    }

    @Test
    void aStepWaitsWithoutItsCaller() {
        CompletableFuture<Boolean> answer = this.ask(NEAR);
        assertEquals(0, this.steps.get());

        this.finish(-1, -1, index(16, 16));
        assertEquals(0, this.steps.get(), "the step ran on the thread of the search");
        assertEquals(1, this.resumed.size());

        this.runResumed();
        assertTrue(answer.join());
        assertEquals(1, this.steps.get());
    }

    @Test
    void aStepRunsAtOnceWhereTheAnswerIsKnown() {
        this.ask(NEAR);
        this.finish(-1, -1);
        this.runResumed();

        assertFalse(this.ask(NEAR).join());
        assertTrue(this.resumed.isEmpty());
        assertEquals(2, this.steps.get());
    }

    @Test
    void aHeldRegionHoldsNoOther() {
        CompletableFuture<Boolean> held = this.ask(NEAR);
        CompletableFuture<Boolean> other = this.ask(FAR);
        this.finish(2, 2);
        this.runResumed();

        assertFalse(other.join());
        assertFalse(held.isDone());

        this.finish(-1, -1);
        this.runResumed();
        assertFalse(held.join());
    }

    /** The search fails the test if a region gets a second one. */
    @Test
    void allWhoAskTogetherShareOneSearch() {
        int threads = 8;
        CountDownLatch answered = new CountDownLatch(threads);
        Threads.runTogether(threads, LIMIT, _ -> this.terrain.whenKnown(NEAR, RANGE, Runnable::run, () ->
                CompletableFuture.completedFuture(this.terrain.isAround(NEAR, RANGE))).thenAccept(isOld -> {
                    assertTrue(isOld);
                    answered.countDown();
                }));
        assertEquals(Set.of(new ChunkPos(-1, -1)), this.searches.keySet());
        assertEquals(threads, answered.getCount());

        this.finish(-1, -1, index(16, 16));
        assertEquals(0, answered.getCount());
    }

    /** All four are searched at the same time, and the last one counts as much as the first. */
    @Test
    void aChunkAtTheOriginNeedsAllFourRegions() {
        CompletableFuture<Boolean> answer = this.ask(new ChunkPos(6, 6));
        assertEquals(Set.of(new ChunkPos(-1, -1), new ChunkPos(-1, 0), new ChunkPos(0, -1), new ChunkPos(0, 0)),
                this.searches.keySet());

        this.finish(0, 0);
        this.finish(-1, 0);
        this.finish(0, -1);
        assertTrue(this.resumed.isEmpty());

        // The chunk -1 -1, seven away on both axes.
        this.finish(-1, -1, index(31, 31));
        this.runResumed();
        assertTrue(answer.join());

        assertFalse(this.ask(new ChunkPos(7, 6)).join());
        assertFalse(this.ask(new ChunkPos(6, 7)).join());
    }

    /** Compared with a look at every chunk of the square, in the sixteen regions around the origin. */
    @Test
    void findsOldChunksAcrossTheOrigin() {
        Random random = new Random(42);
        for (int regionX = -2; regionX <= 1; regionX++) {
            for (int regionZ = -2; regionZ <= 1; regionZ++) {
                this.terrain.whenKnown(new ChunkPos(regionX * 32 + 16, regionZ * 32 + 16), 0, Runnable::run,
                        () -> CompletableFuture.completedFuture(null));
                this.finish(regionX, regionZ, random.ints(3, 0, 32 * 32).toArray());
            }
        }

        for (int x = -56; x < 56; x++) {
            for (int z = -56; z < 56; z++) {
                ChunkPos pos = new ChunkPos(x, z);
                assertEquals(this.isAnyOld(pos), this.ask(pos).join(), () -> "around " + pos);
            }
        }
    }

    private boolean isAnyOld(ChunkPos pos) {
        for (int x = pos.x() - RANGE; x <= pos.x() + RANGE; x++) {
            for (int z = pos.z() - RANGE; z <= pos.z() + RANGE; z++) {
                ChunkPos region = new ChunkPos(Math.floorDiv(x, 32), Math.floorDiv(z, 32));
                if (this.searches.get(region).join().get(index(Math.floorMod(x, 32), Math.floorMod(z, 32)))) {
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    void aFailedSearchFailsTheStepAndIsRepeatedForTheNext() {
        IOException cause = new IOException("no search");
        CompletableFuture<Boolean> failed = this.ask(NEAR);
        this.searches.remove(new ChunkPos(-1, -1)).completeExceptionally(cause);
        assertFalse(failed.isDone(), "the failure passed the executor");
        this.runResumed();

        Throwable reported = assertThrows(CompletionException.class, failed::join).getCause();
        assertTrue(reported.getMessage().contains(NEAR.toString()), reported.getMessage());
        Throwable root = reported;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertSame(cause, root);
        assertEquals(0, this.steps.get());

        CompletableFuture<Boolean> repeated = this.ask(NEAR);
        this.finish(-1, -1, index(16, 16));
        this.runResumed();
        assertTrue(repeated.join());
    }

    /** One that can't even begin must not leave others waiting. */
    @Test
    void aSearchThatDoesNotBeginFailsTheStep() {
        OldTerrain refused = new OldTerrain((_, _) -> {
            throw new IllegalStateException("no search");
        });
        CompletableFuture<Void> step = refused.whenKnown(NEAR, RANGE, Runnable::run, () -> {
            throw new AssertionError("the step ran without an answer");
        });
        assertThrows(CompletionException.class, step::join);
    }

    /** Minecraft's executors ignore what comes after they are closed, before the storage is. */
    @Test
    void closingCancelsTheStepsThatWait() {
        CompletableFuture<Void> dropped = this.terrain.whenKnown(NEAR, RANGE, _ -> { }, () -> {
            throw new AssertionError("the step ran");
        });
        this.finish(-1, -1);
        CompletableFuture<Boolean> searching = this.ask(FAR);
        assertFalse(dropped.isDone());

        this.terrain.close();
        this.terrain.close();
        assertTrue(dropped.isCancelled());
        assertTrue(searching.isCancelled());

        // Its search ends after that, and the executor still gets to it.
        this.finish(2, 2);
        this.runResumed();
        assertEquals(0, this.steps.get());
        assertTrue(this.ask(new ChunkPos(-80, 80)).isCancelled());
    }

    /** One that began before the close isn't cancelled, and ends as it would have. */
    @Test
    void closingLeavesAStepThatRuns() {
        CompletableFuture<Integer> running = new CompletableFuture<>();
        CompletableFuture<Integer> step = this.terrain.whenKnown(NEAR, RANGE, Runnable::run, () -> running);
        this.finish(-1, -1);
        this.terrain.close();
        assertFalse(step.isDone());
        running.complete(3);
        assertEquals(3, step.join());
    }

    @Test
    void onlyAStepThatWaitedMayAsk() {
        assertThrows(IllegalStateException.class, () -> this.terrain.isAround(NEAR, RANGE));
        assertTrue(this.searches.isEmpty(), "the question began a search");

        CompletableFuture<Void> step = this.terrain.whenKnown(NEAR, RANGE, Runnable::run, () -> {
            assertFalse(this.terrain.isAround(NEAR, RANGE));
            assertThrows(IllegalStateException.class, () -> this.terrain.isAround(FAR, RANGE));
            assertThrows(IllegalStateException.class, () -> this.terrain.isAround(NEAR, RANGE + 1));
            return CompletableFuture.completedFuture(null);
        });
        this.finish(-1, -1);
        step.join();
        assertThrows(IllegalStateException.class, () -> this.terrain.isAround(NEAR, RANGE));
    }

    /** It waits for two regions. The one with the old chunk is forgotten before the other is found. */
    @Test
    void aForgottenRegionStillCountsForWhoWaitedForIt() {
        CompletableFuture<Boolean> waiting = this.ask(new ChunkPos(2, 16));
        this.finish(-1, 0, index(31, 16));
        for (int i = 0; i < OldTerrain.MAX_REGIONS; i++) {
            this.ask(new ChunkPos((i + 10) * ChunkPos.REGION_SIZE + 16, 16));
            this.finish(i + 10, 0);
        }
        this.searches.remove(new ChunkPos(-1, 0));

        this.finish(0, 0);
        this.runResumed();
        assertTrue(waiting.join());

        // The next one has it searched again.
        CompletableFuture<Boolean> next = this.ask(new ChunkPos(2, 16));
        assertFalse(next.isDone());
        this.finish(-1, 0, index(31, 16));
        this.runResumed();
        assertTrue(next.join());
    }

    /** Begins to look at a chunk, and then keeps its file until it is released. */
    private static final class HeldScan implements SkipAll {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public ValueResult visitRootEntry(TagType<?> type) {
            this.entered.countDown();
            Threads.await(this.released, "the held file was not released");
            return ValueResult.HALT;
        }
    }

    @Test
    void aBusyFileDelaysOnlyTheStepsNearIt(@TempDir Path folder) throws IOException {
        CompoundTag old = new CompoundTag();
        old.put("blending_data", new CompoundTag());
        HeldScan hold = new HeldScan();
        try (ChunkFiles files = new ChunkFiles(new RegionStorageInfo("test", Level.OVERWORLD, "chunk"), folder,
                false)) {
            try {
                files.store(NEAR, () -> old).join();
                files.scan(NEAR, hold);
                Threads.await(hold.entered, "the file is not held");

                OldTerrain onDisk = new OldTerrain((regionX, regionZ) -> files.findOldChunks(regionX, regionZ,
                        chunk -> chunk.getCompound("blending_data").isPresent()));
                CompletableFuture<Boolean> held = onDisk.whenKnown(NEAR, RANGE, Runnable::run, () ->
                        CompletableFuture.completedFuture(onDisk.isAround(NEAR, RANGE)));
                CompletableFuture<Boolean> other = onDisk.whenKnown(FAR, RANGE, Runnable::run, () ->
                        CompletableFuture.completedFuture(onDisk.isAround(FAR, RANGE)));
                Threads.await(other::isDone, "the other region waits for the held file");
                assertFalse(other.join());
                assertFalse(held.isDone());

                hold.released.countDown();
                Threads.await(held::isDone, "the held file did not go on");
                assertTrue(held.join());
            } finally {
                hold.released.countDown();
            }
        }
    }
}
