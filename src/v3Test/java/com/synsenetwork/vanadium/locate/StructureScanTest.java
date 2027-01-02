package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.locate.StructureWalk.Candidate;
import com.synsenetwork.vanadium.locate.StructureWalk.Group;
import com.synsenetwork.vanadium.travel.ChunkLoad;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressStructure;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the server's. Workers, files and chunks answer when a test says so. */
final class StructureScanTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final Structure.StructureSettings SETTINGS = new Structure.StructureSettings(HolderSet.empty());
    private static final Holder<Structure> FORTRESS = Holder.direct(new NetherFortressStructure(SETTINGS));
    private static final Holder<Structure> STRONGHOLD = Holder.direct(new StrongholdStructure(SETTINGS));
    private static final long SEED = 9_121_988L;

    /** Negative, and not at the edge of its chunk. */
    private static final BlockPos ORIGIN = new BlockPos(-3, 64, -21);

    private static final Group GRID = new Group(
            new RandomSpreadStructurePlacement(5, 2, RandomSpreadType.LINEAR, 31), List.of(FORTRESS, STRONGHOLD));
    private static final Group OTHER_GRID = new Group(
            new RandomSpreadStructurePlacement(9, 3, RandomSpreadType.LINEAR, 32), List.of(STRONGHOLD));
    private static final ConcentricRingsStructurePlacement RING_PLACEMENT =
            new ConcentricRingsStructurePlacement(32, 3, 4, HolderSet.empty());
    private static final Group RINGS = new Group(RING_PLACEMENT, List.of(STRONGHOLD));

    private static final int MAX_VISITS = 100_000;

    private static final class Loading implements ChunkLoad {
        private final ChunkPos chunk;
        private Future.State state = Future.State.RUNNING;
        private boolean closed;

        private Loading(ChunkPos chunk) {
            this.chunk = chunk;
        }

        @Override
        public Future.State state() {
            return this.state;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    private record Look(List<Candidate> candidates, CompletableFuture<StructureChunks.Sighting[]> result) {
    }

    private static final class SlowLevel implements StructureChunks {
        private final Map<ChunkPos, Set<Holder<Structure>>> starts = new HashMap<>();

        /** Chunks that only their starts can tell about, whether or not they have some. */
        private final Set<ChunkPos> unclear = new HashSet<>();
        private final List<ChunkPos> rings = new ArrayList<>();
        private final List<Look> looks = new ArrayList<>();
        private final List<Loading> loads = new ArrayList<>();
        private boolean areRingsKnown = true;
        private boolean closed;

        private void add(ChunkPos chunk, Holder<Structure> structure) {
            this.starts.computeIfAbsent(chunk, _ -> new HashSet<>()).add(structure);
        }

        private long openLooks() {
            return this.looks.stream().filter(look -> !look.result.isDone()).count();
        }

        private void answer(Look look) {
            look.result.complete(look.candidates.stream().map(candidate -> {
                if (this.unclear.contains(candidate.chunk())) {
                    return Sighting.NEEDS_CHUNK;
                }
                Holder<Structure> structure = this.find(candidate.chunk(), candidate.group().structures());
                return structure == null ? Sighting.ABSENT : Sighting.present(structure);
            }).toArray(Sighting[]::new));
        }

        private void answerAll() {
            this.looks.stream().filter(look -> !look.result.isDone()).forEach(this::answer);
            this.loads.forEach(load -> load.state = Future.State.SUCCESS);
        }

        private @Nullable Holder<Structure> find(ChunkPos chunk, List<Holder<Structure>> structures) {
            Set<Holder<Structure>> present = this.starts.getOrDefault(chunk, Set.of());
            return structures.stream().filter(present::contains).findFirst().orElse(null);
        }

        @Override
        public boolean areRingsKnown() {
            return this.areRingsKnown;
        }

        @Override
        public List<ChunkPos> ringPositions(ConcentricRingsStructurePlacement placement) {
            assertTrue(this.areRingsKnown, "the server thread would wait for the strongholds");
            return this.rings;
        }

        @Override
        public CompletableFuture<Sighting[]> look(List<Candidate> candidates) {
            CompletableFuture<Sighting[]> result = new CompletableFuture<>();
            this.looks.add(new Look(candidates, result));
            return result;
        }

        @Override
        public ChunkLoad load(ChunkPos chunk) {
            assertTrue(this.loads.stream().allMatch(load -> load.closed), "two chunks are loaded at a time");
            Loading load = new Loading(chunk);
            this.loads.add(load);
            return load;
        }

        @Override
        public @Nullable Holder<Structure> startIn(ChunkPos chunk, List<Holder<Structure>> structures) {
            Loading load = this.loads.getLast();
            assertTrue(load.chunk.equals(chunk) && load.state == Future.State.SUCCESS && !load.closed,
                    "the chunk isn't there");
            return this.find(chunk, structures);
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    private final SlowLevel level = new SlowLevel();

    private StructureScan scan(Group... groups) {
        return new StructureScan(this.level, ORIGIN, List.of(groups), SEED);
    }

    private @Nullable Pair<BlockPos, Holder<Structure>> finish(StructureScan scan) {
        for (int i = 0; i < MAX_VISITS; i++) {
            if (scan.advance()) {
                assertTrue(this.level.loads.stream().allMatch(load -> load.closed), "a chunk is still held");
                return scan.found();
            }
            this.level.answerAll();
        }
        throw new AssertionError("the scan does not end");
    }

    private static ChunkPos cell(Group group, int x, int z) {
        RandomSpreadStructurePlacement placement = (RandomSpreadStructurePlacement) group.placement();
        return placement.getPotentialStructureChunk(SEED,
                SectionPos.blockToSectionCoord(ORIGIN.getX()) + placement.spacing() * x,
                SectionPos.blockToSectionCoord(ORIGIN.getZ()) + placement.spacing() * z);
    }

    private static Pair<BlockPos, Holder<Structure>> at(Group group, ChunkPos chunk, Holder<Structure> structure) {
        return Pair.of(group.placement().getLocatePos(chunk), structure);
    }

    /** {@code ChunkGenerator.findNearestMapStructure} and the two methods under it, for a level that has no waits. */
    private @Nullable Pair<BlockPos, Holder<Structure>> vanilla(List<Group> groups) {
        Pair<BlockPos, Holder<Structure>> nearest = null;
        double distance = Double.MAX_VALUE;
        for (Group group : groups) {
            if (group == RINGS) {
                double closest = Double.MAX_VALUE;
                Pair<BlockPos, Holder<Structure>> generating = null;
                for (ChunkPos chunk : this.level.rings) {
                    double ringDistance = new BlockPos(chunk.getMinBlockX() + 8, 32, chunk.getMinBlockZ() + 8)
                            .distSqr(ORIGIN);
                    Holder<Structure> structure = this.level.find(chunk, group.structures());
                    if (structure != null && ringDistance < closest) {
                        closest = ringDistance;
                        generating = at(group, chunk, structure);
                    }
                }
                if (generating != null && ORIGIN.distSqr(generating.getFirst()) < distance) {
                    distance = ORIGIN.distSqr(generating.getFirst());
                    nearest = generating;
                }
            }
        }

        for (int radius = 0; radius <= 100; radius++) {
            boolean foundSomething = false;
            for (Group group : groups) {
                Pair<BlockPos, Holder<Structure>> first = group == RINGS ? null : this.firstOnEdge(group, radius);
                if (first != null) {
                    foundSomething = true;
                    if (ORIGIN.distSqr(first.getFirst()) < distance) {
                        distance = ORIGIN.distSqr(first.getFirst());
                        nearest = first;
                    }
                }
            }
            if (foundSomething) {
                return nearest;
            }
        }
        return nearest;
    }

    private @Nullable Pair<BlockPos, Holder<Structure>> firstOnEdge(Group group, int radius) {
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (Math.abs(x) != radius && Math.abs(z) != radius) {
                    continue;
                }
                ChunkPos chunk = cell(group, x, z);
                Holder<Structure> structure = this.level.find(chunk, group.structures());
                if (structure != null) {
                    return at(group, chunk, structure);
                }
            }
        }
        return null;
    }

    /** Few and many structures, some only known from their chunks, and chunks that turn out to have none. */
    @Test
    void findsWhatVanillaFinds() {
        List<Group> groups = List.of(GRID, RINGS, OTHER_GRID);
        for (int round = 0; round < 60; round++) {
            Random random = new Random(round);
            this.level.starts.clear();
            this.level.unclear.clear();
            this.level.rings.clear();
            this.level.looks.clear();
            this.level.loads.clear();
            for (int i = 0; i < 12; i++) {
                this.level.rings.add(new ChunkPos(random.nextInt(-400, 400), random.nextInt(-400, 400)));
            }
            List<ChunkPos> places = new ArrayList<>(this.level.rings);
            int reach = 2 + round % 40;
            for (int i = 0; i < 12; i++) {
                places.add(cell(i % 2 == 0 ? GRID : OTHER_GRID, random.nextInt(-reach, reach + 1),
                        random.nextInt(-reach, reach + 1)));
            }
            for (ChunkPos place : places) {
                if (random.nextInt(4) == 0) {
                    this.level.add(place, random.nextBoolean() ? FORTRESS : STRONGHOLD);
                }
                if (random.nextBoolean()) {
                    this.level.unclear.add(place);
                }
            }

            int seed = round;
            assertEquals(this.vanilla(groups), this.finish(this.scan(GRID, RINGS, OTHER_GRID)),
                    () -> "with the seed " + seed);
        }
    }

    /** One that is closer in a later round is not found, as in vanilla. */
    @Test
    void takesTheFirstCellOfARound() {
        this.level.add(cell(GRID, -2, 2), FORTRESS);
        this.level.add(cell(GRID, 2, 0), FORTRESS);
        assertEquals(at(GRID, cell(GRID, -2, 2), FORTRESS), this.finish(this.scan(GRID)));
    }

    @Test
    void takesTheFirstWantedStructureOfAChunk() {
        ChunkPos chunk = cell(GRID, 1, -1);
        this.level.add(chunk, STRONGHOLD);
        this.level.add(chunk, FORTRESS);
        this.level.unclear.add(chunk);
        assertEquals(at(GRID, chunk, FORTRESS), this.finish(this.scan(GRID)));
    }

    /** With a structure in the last cell, and then without any. */
    @Test
    void endsAtVanillasRadius() {
        this.level.add(cell(GRID, 101, 0), FORTRESS);
        assertNull(this.finish(this.scan(GRID)));
        int cells = this.level.looks.stream().mapToInt(look -> look.candidates.size()).sum();
        assertEquals(201 * 201, cells, "not every cell was looked at once");

        this.level.add(cell(GRID, 100, 100), FORTRESS);
        assertEquals(at(GRID, cell(GRID, 100, 100), FORTRESS), this.finish(this.scan(GRID)));
    }

    @Test
    void looksNoFartherAheadThanItHasCome() {
        StructureScan scan = this.scan(GRID);
        assertFalse(scan.advance());
        assertFalse(scan.advance());
        assertEquals(1, this.level.openLooks(), "a scan that waits has asked for more");

        for (int i = 0; i < 4 * StructureScan.MAX_BATCHES; i++) {
            this.level.answerAll();
            assertFalse(scan.advance());
            assertTrue(this.level.openLooks() <= StructureScan.MAX_BATCHES);
        }
        scan.advance();
        assertEquals(StructureScan.MAX_BATCHES, this.level.openLooks());
    }

    /** Nothing that comes later may overtake it, because it could be the first of its round. */
    @Test
    void waitsForTheOldestBatch() {
        StructureScan scan = this.scan(GRID);
        scan.advance();
        this.level.answerAll();
        scan.advance();
        scan.advance();
        assertEquals(2, this.level.openLooks());

        Candidate later = this.level.looks.getLast().candidates.getFirst();
        this.level.add(later.chunk(), FORTRESS);
        this.level.answer(this.level.looks.getLast());
        assertFalse(scan.advance());
        assertNull(scan.found(), "a place counted before an earlier one");
        assertEquals(at(GRID, later.chunk(), FORTRESS), this.finish(scan));
    }

    @Test
    void waitsForTheStrongholds() {
        this.level.areRingsKnown = false;
        this.level.rings.add(new ChunkPos(-90, 4));
        this.level.add(new ChunkPos(-90, 4), STRONGHOLD);
        StructureScan scan = this.scan(RINGS);
        assertFalse(scan.advance());
        assertTrue(this.level.looks.isEmpty());

        this.level.areRingsKnown = true;
        assertEquals(at(RINGS, new ChunkPos(-90, 4), STRONGHOLD), this.finish(scan));
    }

    private StructureScan scanThatLoads() {
        this.level.unclear.add(cell(GRID, 0, 0));
        StructureScan scan = this.scan(GRID);
        scan.advance();
        this.level.looks.forEach(this.level::answer);
        assertFalse(scan.advance(), "a scan is over that needs a chunk");
        assertFalse(scan.advance());
        assertEquals(1, this.level.loads.size());
        assertFalse(this.level.loads.getFirst().closed);
        return scan;
    }

    @Test
    void closeLetsGoOfTheChunk() {
        StructureScan scan = this.scanThatLoads();
        scan.close();
        scan.close();
        assertTrue(this.level.loads.getFirst().closed);
        assertTrue(this.level.closed, "the jobs in the background go on");
    }

    /** Never as if the chunk had nothing. Whoever asked closes the scan then. */
    @Test
    void failsWithAChunk() {
        StructureScan scan = this.scanThatLoads();
        this.level.loads.getFirst().state = Future.State.FAILED;
        assertThrows(IllegalStateException.class, scan::advance);
        scan.close();
        assertTrue(this.level.loads.getFirst().closed);
    }

    @Test
    void failsWithAJob() {
        StructureScan scan = this.scan(GRID);
        scan.advance();
        this.level.looks.getFirst().result.completeExceptionally(new IllegalStateException("meant to fail"));
        RuntimeException failure = assertThrows(RuntimeException.class, scan::advance);
        assertNotNull(failure.getCause());
        assertEquals("meant to fail", failure.getCause().getMessage());
    }
}
