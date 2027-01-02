package com.synsenetwork.vanadium.structure;

import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.generation.GenerationTurns.Progress;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.structure.StructureReferences.SourceChunks;
import com.synsenetwork.vanadium.turn.TurnPool;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test is the dispatcher. That vanilla finds the same in real chunks is for the live run. */
@Timeout(60)
final class StructureReferencesTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int RANGE = 8;

    /** Its blocks are those from -48 to -33 and from -80 to -65. */
    private static final ChunkPos CHUNK = new ChunkPos(-3, -5);

    private static final Structure PLAIN = new StrongholdStructure(
            new Structure.StructureSettings(HolderSet.empty()));

    /** Its bounds are 12 blocks wider on each side than its pieces. */
    private static final Structure BEARDED = new StrongholdStructure(
            new Structure.StructureSettings.Builder(HolderSet.empty())
                    .terrainAdapation(TerrainAdjustment.BEARD_THIN).build());

    /** Only has bounds. */
    private static final class Piece extends StructurePiece {
        Piece(BoundingBox bounds) {
            super(StructurePieceType.STRONGHOLD_STRAIGHT, 0, bounds);
        }

        @Override
        protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        }

        @Override
        public void postProcess(WorldGenLevel level, StructureManager structureManager, ChunkGenerator generator,
                RandomSource random, BoundingBox chunkBounds, ChunkPos chunkPos, BlockPos referencePos) {
        }
    }

    private record Added(Structure structure, ChunkPos source) {
    }

    /** Notes what it gets. */
    private static final class Target implements StructureAccess {
        private final List<Added> added = new ArrayList<>();

        @Override
        public void addReferenceForStructure(Structure structure, long reference) {
            this.added.add(new Added(structure, ChunkPos.unpack(reference)));
        }

        @Override
        public @Nullable StructureStart getStartForStructure(Structure structure) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setStartForStructure(Structure structure, StructureStart start) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LongSet getReferencesForStructure(Structure structure) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<Structure, LongSet> getAllReferences() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setAllReferences(Map<Structure, LongSet> references) {
            throw new UnsupportedOperationException();
        }
    }

    /** Adding a reference uses none of what a level would give it. */
    private final StructureManager structures = new StructureManager(null, null, null);
    private final Map<ChunkPos, List<StructureStart>> starts = new HashMap<>();

    /** What the dispatcher would run next. */
    private final Queue<Runnable> dispatched = new ConcurrentLinkedQueue<>();
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    private Collection<StructureStart> startsAt(int chunkX, int chunkZ) {
        return this.starts.getOrDefault(new ChunkPos(chunkX, chunkZ), List.of());
    }

    private StructurePiece addStart(Structure structure, ChunkPos source, int minX, int minZ, int maxX, int maxZ) {
        StructurePiece piece = new Piece(new BoundingBox(minX, 0, minZ, maxX, 10, maxZ));
        this.starts.computeIfAbsent(source, _ -> new ArrayList<>())
                .add(new StructureStart(structure, source, 0, new PiecesContainer(List.of(piece))));
        return piece;
    }

    /** One that lies in all of {@link #CHUNK}. */
    private void addStartInside(Structure structure, ChunkPos source) {
        this.addStart(structure, source, CHUNK.getMinBlockX(), CHUNK.getMinBlockZ(), CHUNK.getMaxBlockX(),
                CHUNK.getMaxBlockZ());
    }

    private List<Added> find() {
        Target target = new Target();
        StructureReferences.find(CHUNK, this::startsAt).addTo(target, this.structures, Runnable::run).join();
        return target.added;
    }

    /** The step as the mixin puts it together. */
    private CompletableFuture<Target> step(GenerationTurns generation, SourceChunks sources, Target target,
            Executor minecraft) {
        return generation.supply(Step.REFERENCES, () -> StructureReferences.find(CHUNK, sources), minecraft)
                .thenCompose(found -> found.addTo(target, this.structures, this.dispatched::add));
    }

    private void dispatchNext() {
        await(() -> !this.dispatched.isEmpty(), "nothing came back to the dispatcher");
        this.dispatched.remove().run();
    }

    private TurnPool pool(int workers, int backgroundWorkers) {
        return new TurnPool(workers, 64, backgroundWorkers, (_, thrown) -> this.failure.compareAndSet(null, thrown));
    }

    @Test
    void looksAtEachChunkInRangeOnceInVanillasOrder() {
        List<ChunkPos> expected = new ArrayList<>();
        for (int x = CHUNK.x() - RANGE; x <= CHUNK.x() + RANGE; x++) {
            for (int z = CHUNK.z() - RANGE; z <= CHUNK.z() + RANGE; z++) {
                expected.add(new ChunkPos(x, z));
            }
        }

        List<ChunkPos> visited = new ArrayList<>();
        StructureReferences.find(CHUNK, (chunkX, chunkZ) -> {
            visited.add(new ChunkPos(chunkX, chunkZ));
            return List.of();
        });
        assertEquals(expected, visited);
    }

    /** The order within a saved set depends on it. */
    @Test
    void addsInTheOrderOfTheSources() {
        ChunkPos last = new ChunkPos(CHUNK.x() + RANGE, CHUNK.z() - RANGE);
        ChunkPos first = new ChunkPos(CHUNK.x() - RANGE, CHUNK.z() + RANGE);
        this.addStartInside(PLAIN, last);
        this.addStartInside(BEARDED, CHUNK);
        this.addStartInside(PLAIN, CHUNK);
        this.addStartInside(PLAIN, first);

        assertEquals(List.of(new Added(PLAIN, first), new Added(BEARDED, CHUNK), new Added(PLAIN, CHUNK),
                new Added(PLAIN, last)), this.find());
    }

    @Test
    void onlyBoundsThatReachIntoTheChunkCount() {
        int minX = CHUNK.getMinBlockX();
        int minZ = CHUNK.getMinBlockZ();
        int maxX = CHUNK.getMaxBlockX();
        int maxZ = CHUNK.getMaxBlockZ();
        ChunkPos west = new ChunkPos(-5, -5);
        ChunkPos east = new ChunkPos(0, -5);

        // Next to each side of it.
        this.addStart(PLAIN, west, minX - 20, minZ, minX - 1, maxZ);
        this.addStart(PLAIN, west, minX, minZ - 20, maxX, minZ - 1);
        this.addStart(PLAIN, east, maxX + 1, minZ, maxX + 20, maxZ);
        this.addStart(PLAIN, east, minX, maxZ + 1, maxX, maxZ + 20);
        this.starts.get(west).add(StructureStart.INVALID_START);
        assertEquals(List.of(), this.find());

        this.addStart(PLAIN, west, minX - 20, minZ - 20, minX, minZ);
        this.addStart(PLAIN, east, maxX, maxZ, maxX + 20, maxZ + 20);
        assertEquals(List.of(new Added(PLAIN, west), new Added(PLAIN, east)), this.find());
    }

    @Test
    void theRoomForAdaptedTerrainCounts() {
        ChunkPos source = new ChunkPos(-1, -5);
        int minZ = CHUNK.getMinBlockZ();
        this.addStart(BEARDED, source, CHUNK.getMaxBlockX() + 13, minZ, 0, minZ);
        assertEquals(List.of(), this.find());

        this.addStart(BEARDED, source, CHUNK.getMaxBlockX() + 12, minZ, 0, minZ);
        assertEquals(List.of(new Added(BEARDED, source)), this.find());
    }

    /** Another chunk may place the piece at the same time. */
    @Test
    void piecesAreNotReadAgainOnceTheBoundsAreKnown() {
        StructurePiece piece = this.addStart(PLAIN, CHUNK, CHUNK.getMinBlockX(), CHUNK.getMinBlockZ(),
                CHUNK.getMaxBlockX(), CHUNK.getMaxBlockZ());
        this.starts.get(CHUNK).getFirst().getBoundingBox();
        piece.move(1000, 0, 1000);
        assertEquals(List.of(new Added(PLAIN, CHUNK)), this.find());
    }

    @Test
    void anotherChunkPassesAHeldSearch() {
        this.addStartInside(PLAIN, CHUNK);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        Target heldTarget = new Target();
        Target otherTarget = new Target();
        try (TurnPool pool = this.pool(3, 2); GenerationTurns generation = new GenerationTurns(pool, 2)) {
            try {
                CompletableFuture<Target> held = this.step(generation, (chunkX, chunkZ) -> {
                    entered.countDown();
                    await(gate, "the search was not released");
                    return this.startsAt(chunkX, chunkZ);
                }, heldTarget, this.dispatched::add);
                await(entered, "the held search did not begin");

                CompletableFuture<Target> other = this.step(generation, this::startsAt, otherTarget,
                        this.dispatched::add);
                await(() -> !this.dispatched.isEmpty(), "the other search did not end");
                // The next step must not begin before the chunk has its references, and no worker may add them.
                assertFalse(other.isDone());
                assertTrue(otherTarget.added.isEmpty(), "a worker changed the chunk");
                this.dispatchNext();
                assertSame(otherTarget, other.join());
                assertFalse(held.isDone());
                assertTrue(this.dispatched.isEmpty(), "the held chunk took the dispatcher");

                gate.countDown();
                this.dispatchNext();
                assertSame(heldTarget, held.join());
            } finally {
                // The end of the pool waits for it.
                gate.countDown();
            }
        }
        assertEquals(List.of(new Added(PLAIN, CHUNK)), otherTarget.added);
        assertEquals(otherTarget.added, heldTarget.added);
        assertNull(this.failure.get());
    }

    @Test
    void aChunkWithoutStructuresDoesNotReturnToTheDispatcher() {
        Target target = new Target();
        try (TurnPool pool = this.pool(2, 1); GenerationTurns generation = new GenerationTurns(pool, 1)) {
            assertSame(target, this.step(generation, this::startsAt, target, this.dispatched::add).join());
        }
        assertTrue(this.dispatched.isEmpty() && target.added.isEmpty());
        assertNull(this.failure.get());
    }

    @Test
    void aFailedSearchFailsItsStep() {
        IllegalStateException thrown = new IllegalStateException("no such chunk");
        Target target = new Target();
        try (TurnPool pool = this.pool(2, 1); GenerationTurns generation = new GenerationTurns(pool, 1)) {
            CompletableFuture<Target> step = this.step(generation, (_, _) -> {
                throw thrown;
            }, target, this.dispatched::add);
            assertSame(thrown, assertThrows(CompletionException.class, step::join).getCause());
        }
        assertTrue(this.dispatched.isEmpty() && target.added.isEmpty());
        assertNull(this.failure.get());
    }

    @Test
    void aDispatcherThatRefusesFailsTheStep() {
        this.addStartInside(PLAIN, CHUNK);
        IllegalStateException refusal = new IllegalStateException("closed dispatcher");
        Target target = new Target();
        StructureReferences found = StructureReferences.find(CHUNK, this::startsAt);
        CompletableFuture<Target> step = CompletableFuture.completedFuture(found)
                .thenCompose(references -> references.addTo(target, this.structures, _ -> {
                    throw refusal;
                }));

        assertSame(refusal, assertThrows(CompletionException.class, step::join).getCause());
        assertTrue(target.added.isEmpty());
    }

    @Test
    void aReferenceThatMinecraftRefusesFailsTheStep() {
        this.addStartInside(PLAIN, CHUNK);
        IllegalStateException thrown = new IllegalStateException("the chunk refuses the reference");
        StructureManager refusing = new StructureManager(null, null, null) {
            @Override
            public void addReferenceForStructure(Structure structure, long reference, StructureAccess chunk) {
                throw thrown;
            }
        };
        CompletableFuture<Target> step = StructureReferences.find(CHUNK, this::startsAt)
                .addTo(new Target(), refusing, this.dispatched::add);

        this.dispatchNext();
        assertSame(thrown, assertThrows(CompletionException.class, step::join).getCause());
    }

    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void aRefusedSearchFailsItsStep() {
        this.addStartInside(PLAIN, CHUNK);
        RejectedExecutionException refusal = new RejectedExecutionException("no more jobs");
        Target target = new Target();
        try (TurnPool pool = this.pool(2, 1); GenerationTurns generation = new GenerationTurns(pool, 1)) {
            generation.close();
            CompletableFuture<Target> step = this.step(generation, this::startsAt, target, _ -> {
                throw refusal;
            });
            assertTrue(step.isDone(), "the step never ends");
            assertSame(refusal, assertThrows(CompletionException.class, step::join).getCause());
            assertEquals(new Progress(1, 0, 0, 1), generation.progress(Step.REFERENCES));
        }
        assertTrue(this.dispatched.isEmpty() && target.added.isEmpty());
        assertNull(this.failure.get());
    }

    /** As the server stops, Minecraft's background threads search, and adding stays the dispatcher's. */
    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void closedTurnsHandEachSearchOverOnce() {
        this.addStartInside(PLAIN, CHUNK);
        Queue<Runnable> background = new ConcurrentLinkedQueue<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        List<Target> targets = List.of(new Target(), new Target(), new Target());
        try (TurnPool pool = this.pool(1, 1); GenerationTurns generation = new GenerationTurns(pool, 1)) {
            try {
                CompletableFuture<Target> held = this.step(generation, (chunkX, chunkZ) -> {
                    entered.countDown();
                    await(gate, "the search was not released");
                    return this.startsAt(chunkX, chunkZ);
                }, targets.get(0), background::add);
                await(entered, "the held search did not begin");
                CompletableFuture<Target> waiting = this.step(generation, this::startsAt, targets.get(1),
                        background::add);

                generation.close();
                CompletableFuture<Target> late = this.step(generation, this::startsAt, targets.get(2),
                        background::add);
                assertEquals(2, background.size(), "a search was lost or handed over twice");
                background.forEach(Runnable::run);
                assertEquals(2, this.dispatched.size());
                assertFalse(waiting.isDone() || late.isDone());
                this.dispatchNext();
                this.dispatchNext();
                waiting.join();
                late.join();
                assertFalse(held.isDone());

                // The one that was running ends in its turn.
                gate.countDown();
                this.dispatchNext();
                held.join();
            } finally {
                gate.countDown();
            }
            await(() -> generation.progress(Step.REFERENCES).equals(new Progress(3, 1, 2, 0)),
                    "the searches were miscounted");
        }
        for (Target target : targets) {
            assertEquals(List.of(new Added(PLAIN, CHUNK)), target.added);
        }
        assertNull(this.failure.get());
    }
}
