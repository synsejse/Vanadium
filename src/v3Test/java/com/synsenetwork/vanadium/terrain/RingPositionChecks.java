package com.synsenetwork.vanadium.terrain;

import com.mojang.serialization.MapCodec;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.structure.RingPositions;
import com.synsenetwork.vanadium.structure.RingPositionsAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The strongholds have vanilla's places before the server ticks, and while they are searched a new chunk waits
 * without the thread that generates the others.
 */
final class RingPositionChecks {
    /** In no other check's way. */
    private static final ChunkPos HELD_CHUNK = new ChunkPos(-1800, 1800);

    /** Vanilla's for an eye of ender, in chunks. */
    private static final int LOCATE_RADIUS = 100;

    private static final Duration SEARCH_LIMIT = Duration.ofSeconds(60);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(60);

    private static final Field POSITIONS =
            Reflection.field(ChunkGeneratorStructureState.class, "vanadium$ringPositions");
    private static final Field KNOWN = Reflection.field(RingPositions.class, "known");
    private static final Field WORLDGEN = Reflection.field(ChunkMap.class, "worldgenTaskDispatcher");

    /** The level's own biomes, for which every search has to wait. */
    private static final class HeldBiomes extends BiomeSource {
        private final BiomeSource biomes;
        private final CountDownLatch gate;

        HeldBiomes(BiomeSource biomes, CountDownLatch gate) {
            this.biomes = biomes;
            this.gate = gate;
        }

        @Override
        protected MapCodec<? extends BiomeSource> codec() {
            throw new UnsupportedOperationException("only for searches");
        }

        @Override
        protected Stream<Holder<Biome>> collectPossibleBiomes() {
            return this.biomes.possibleBiomes().stream();
        }

        @Override
        public BiomeResolver createResolver(Climate.Sampler sampler) {
            Threads.await(this.gate);
            return this.biomes.createResolver(sampler);
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ChunkGeneratorStructureState structures;
    private final ConcentricRingsStructurePlacement strongholds;
    private final RemoteChunk chunk;

    /** Whether every level knew its positions when the start was over. */
    private final boolean wereKnownAtStart;

    /** What searches the same places again. */
    private @Nullable ChunkGeneratorStructureState searchedAgain;
    private final List<String> steps = new ArrayList<>();
    private final Queue<Runnable> resumed = new ArrayDeque<>();

    /** The level's own, while a search that never ended stands in for them. */
    private @Nullable RingPositions replaced;
    private final CompletableFuture<Void> heldSearch = new CompletableFuture<>();
    private final CompletableFuture<Void> otherWork = new CompletableFuture<>();

    /** As the server has started, before its first tick. */
    RingPositionChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.structures = this.level.getChunkSource().getGeneratorState();
        this.strongholds = (ConcentricRingsStructurePlacement) server.registryAccess()
                .lookupOrThrow(Registries.STRUCTURE_SET).getOrThrow(BuiltinStructureSets.STRONGHOLDS).value()
                .placement();
        this.chunk = new RemoteChunk(this.level, HELD_CHUNK);

        boolean areKnown = true;
        for (ServerLevel each : server.getAllLevels()) {
            areKnown &= positionsOf(each.getChunkSource().getGeneratorState()).areKnown();
        }
        this.wereKnownAtStart = areKnown;
    }

    /** Lets the held chunk go on. Calling it again does nothing. */
    void release() {
        if (this.replaced != null) {
            Reflection.set(POSITIONS, this.structures, this.replaced);
            this.replaced = null;
            this.heldSearch.complete(null);
        }
        this.chunk.removeTickets();
    }

    void schedule(TickedChecks checks) {
        checks.then("rings: every level has its positions before the first tick", () ->
                check(this.wereKnownAtStart, "a level still searched when the server had started"));

        checks.then("rings: a step waits for searches that are held", this::searchAgain);
        checks.await("rings: the searches are over", SEARCH_LIMIT, () ->
                positionsOf(this.requireSearchedAgain()).areKnown());
        checks.then("rings: the step goes on and the positions are the same", this::checkSearchedAgain);
        checks.then("rings: an eye of ender finds one of them", this::checkLocate);

        checks.then("rings: ask for a chunk while the positions are missing", this::holdChunk);
        checks.await("rings: its structures wait", GENERATION_LIMIT, () -> {
            check(this.chunk.terrain() == null, "the chunk has terrain without structures");
            CompletableFuture<Void> known = Reflection.get(KNOWN, positionsOf(this.structures));
            return known.getNumberOfDependents() > 0;
        });
        checks.then("rings: give the thread of the new chunks other work", this::submitOtherWork);
        checks.await("rings: the thread has done it", GENERATION_LIMIT, this.otherWork::isDone);
        checks.then("rings: the chunk still waits, and then goes on", () -> {
            this.checkChunkWaits();
            Reflection.set(POSITIONS, this.structures, Objects.requireNonNull(this.replaced, "nothing was held"));
            this.replaced = null;
            this.heldSearch.complete(null);
        });
        checks.await("rings: the chunk is there", GENERATION_LIMIT, () -> this.chunk.terrain() != null);
        checks.then("rings: remove the ticket", this.chunk::removeTickets);
        checks.await("rings: the chunk is unloaded", UNLOAD_LIMIT, () -> !this.chunk.isPresent());
    }

    private static RingPositions positionsOf(ChunkGeneratorStructureState structures) {
        return ((RingPositionsAccess) structures).vanadium$ringPositions();
    }

    /** With the seed and the biomes of the level. The gate is only closed during this step. */
    private void searchAgain() {
        CountDownLatch gate = new CountDownLatch(1);
        try {
            ChunkGeneratorStructureState state = ChunkGeneratorStructureState.createForNormal(
                    this.structures.randomState(), this.level.getSeed(), this.structures.getDimensionOrigin(),
                    new HeldBiomes(this.level.getChunkSource().getGenerator().getBiomeSource(), gate),
                    this.server.registryAccess().lookupOrThrow(Registries.STRUCTURE_SET));
            this.searchedAgain = state;
            RingPositions positions = positionsOf(state);
            positions.whenKnown(this::resume, () -> {
                this.steps.add("step");
                return CompletableFuture.completedFuture(null);
            });
            check(!positions.areKnown() && this.steps.isEmpty(), "the step didn't wait for the searches");
        } finally {
            gate.countDown();
        }
    }

    /** From the thread of the last search. */
    private void resume(Runnable step) {
        synchronized (this.resumed) {
            this.resumed.add(step);
        }
    }

    private ChunkGeneratorStructureState requireSearchedAgain() {
        return Objects.requireNonNull(this.searchedAgain, "nothing was searched again");
    }

    private void checkSearchedAgain() {
        // What waits for the searches may still be on its way here when they are known to be over.
        Threads.await(() -> {
            synchronized (this.resumed) {
                return !this.resumed.isEmpty();
            }
        }, "the step was not resumed");
        check(this.steps.isEmpty(), "the step ran on the thread of a search");
        synchronized (this.resumed) {
            this.resumed.remove().run();
        }
        check(this.steps.size() == 1, "the resumed step didn't run");

        List<ChunkPos> expected = this.requireSearchedAgain().getRingPositionsFor(this.strongholds);
        List<ChunkPos> actual = this.structures.getRingPositionsFor(this.strongholds);
        check(actual != null && actual.size() == this.strongholds.count(), "the level has no strongholds");
        check(actual.equals(expected), () -> "the strongholds are at " + actual + " and not at " + expected);
    }

    private void checkLocate() {
        BlockPos found = this.level.findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, BlockPos.ZERO,
                LOCATE_RADIUS, false);
        check(found != null, "no stronghold was found");
        List<ChunkPos> positions = this.structures.getRingPositionsFor(this.strongholds);
        check(positions != null && positions.contains(ChunkPos.containing(found)),
                () -> "there should be no stronghold at " + found);
    }

    private void holdChunk() {
        this.replaced = positionsOf(this.structures);
        Reflection.set(POSITIONS, this.structures, new RingPositions(List.of(this.heldSearch)));
        this.chunk.askForTerrain();
    }

    /** For another place, and behind everything that has been asked for. */
    private void submitOtherWork() {
        ChunkTaskDispatcher worldgen = Reflection.get(WORLDGEN, this.level.getChunkSource().chunkMap);
        worldgen.submit(() -> this.otherWork.complete(null), ChunkPos.pack(-HELD_CHUNK.x(), -HELD_CHUNK.z()),
                () -> ChunkLevel.MAX_LEVEL);
    }

    private void checkChunkWaits() {
        ChunkHolder holder = this.level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(HELD_CHUNK.pack());
        ChunkStatus status = holder == null ? null : holder.getLatestStatus();
        check(status == null || status.isBefore(ChunkStatus.STRUCTURE_STARTS),
                () -> "the chunk didn't wait and is at the step " + status);
    }
}
