package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Progress;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.turn.WorkerTurns;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Chunks at the corner of a structure, where its bounds end, and all chunks around them refer to the structures that
 * vanilla's own code finds for them, in the same order and the same saved form. One corner has negative coordinates
 * and the other positive ones. Workers find the references, and the thread of the new chunks adds them.
 */
final class StructureReferenceChecks {
    /** Of the two corners' structures, in chunks from the origin on both axes. In no other check's way. */
    private static final int DISTANCE = 6400;
    private static final int MAX_SEARCHED_CHUNKS = 20_000;

    /** How far vanilla looks for structures, in chunks. */
    private static final int RANGE = 8;

    /** The terrain of a chunk needs the biomes of as many around it, which come after the references. */
    private static final int COMPARED_RADIUS = 1;
    private static final int COMPARED_CHUNKS = (2 * COMPARED_RADIUS + 1) * (2 * COMPARED_RADIUS + 1);

    private static final Duration SEARCH_LIMIT = Duration.ofSeconds(120);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(60);

    private static final Field STRUCTURE_MANAGER = Reflection.field(ServerLevel.class, "structureManager");
    private static final Field STRUCTURE_CHECK = Reflection.field(StructureManager.class, "structureCheck");
    private static final Method PACK_STRUCTURES = Reflection.method(SerializableChunkData.class, "packStructureData",
            StructurePieceSerializationContext.class, ChunkPos.class, Map.class, Map.class);

    /**
     * @param source    the chunk that has the start
     * @param corner    the last chunk that the bounds reach into on both axes
     * @param direction from the source to the corner on the x-axis, 1 or -1. On the z-axis it is always -1
     */
    private record Corner(Structure structure, ChunkPos source, ChunkPos corner, int direction) {
    }

    /** The level's own, which notes who adds references. Vanilla's step would add them through another one. */
    private static final class NotedStructures extends StructureManager {
        private final Set<ChunkPos> changed = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean wasOnWorker = new AtomicBoolean();

        NotedStructures(ServerLevel level, StructureCheck known) {
            super(level, level.getServer().getWorldGenSettings().options(), known);
        }

        @Override
        public void addReferenceForStructure(Structure structure, long reference, StructureAccess chunk) {
            this.changed.add(((ChunkAccess) chunk).getPos());
            if (WorkerTurns.isWorker()) {
                this.wasOnWorker.set(true);
            }
            super.addReferenceForStructure(structure, reference, chunk);
        }
    }

    private final ServerLevel level;
    private final VanadiumServer vanadium;
    private final StructureManager original;
    private final NotedStructures noted;

    /** The search for the corners, once it has begun. */
    private @Nullable CompletableFuture<List<Corner>> search;
    private final List<RemoteChunk> chunks = new ArrayList<>();

    /** From {@link #askForCorners} on. */
    private @Nullable Progress before;

    StructureReferenceChecks(ServerLevel level) {
        this.level = level;
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        this.original = level.structureManager();
        this.noted = new NotedStructures(level, Reflection.get(STRUCTURE_CHECK, this.original));
    }

    /** Also after a failure. Calling it again does nothing. */
    void release() {
        if (this.level.structureManager() == this.noted) {
            Reflection.set(STRUCTURE_MANAGER, this.level, this.original);
        }
        this.chunks.forEach(RemoteChunk::removeTickets);
    }

    void schedule(TickedChecks checks) {
        // On a thread of its own, so that the server goes on.
        checks.then("references: look for two structures", () -> this.search = CompletableFuture.supplyAsync(
                () -> List.of(this.findCorner(-1), this.findCorner(1)),
                command -> Thread.ofPlatform().daemon().name("structure reference checks").start(command)));
        checks.await("references: the structures are found", SEARCH_LIMIT, () -> this.requireSearch().isDone());

        checks.then("references: ask for the chunks at their corners", this::askForCorners);
        checks.await("references: the chunks are there", GENERATION_LIMIT, () -> {
            boolean areThere = true;
            for (RemoteChunk chunk : this.chunks) {
                // All of them each time, because the first call for each is what asks for it.
                areThere &= chunk.terrain() != null;
            }
            return areThere;
        });
        checks.then("references: they are vanilla's", () -> {
            this.requireSearch().join().forEach(this::checkCorner);
            this.checkTurns();
        });

        checks.then("references: remove the tickets", this::release);
        checks.await("references: the chunks are unloaded", UNLOAD_LIMIT, () ->
                this.chunks.stream().noneMatch(RemoteChunk::isPresent));
    }

    private CompletableFuture<List<Corner>> requireSearch() {
        return Objects.requireNonNull(this.search, "nothing was searched");
    }

    /** By all of vanilla's step, on chunks that are in no level, away from the origin. */
    private Corner findCorner(int direction) {
        for (int i = 0; i < MAX_SEARCHED_CHUNKS; i++) {
            ChunkPos pos = new ChunkPos(direction * (DISTANCE + i), direction * DISTANCE);
            ProtoChunk chunk = this.emptyChunk(pos);
            this.level.getChunkSource().getGenerator().createStructures(this.level.registryAccess(),
                    this.level.getChunkSource().getGeneratorState(), this.original, chunk,
                    this.level.getServer().getStructureTemplateManager(), this.level.dimension());
            for (StructureStart start : chunk.getAllStarts().values()) {
                if (!start.isValid()) {
                    continue;
                }

                BoundingBox bounds = start.getBoundingBox();
                ChunkPos corner = new ChunkPos(
                        SectionPos.blockToSectionCoord(direction > 0 ? bounds.maxX() : bounds.minX()),
                        SectionPos.blockToSectionCoord(bounds.minZ()));
                // Another chunk than its own on both axes, and one that vanilla looks for it from.
                if (corner.x() != pos.x() && corner.z() != pos.z()
                        && pos.getChessboardDistance(corner.x(), corner.z()) <= RANGE) {
                    return new Corner(start.getStructure(), pos, corner, direction);
                }
            }
        }
        throw new AssertionError("there is no structure that is large enough to compare");
    }

    private ProtoChunk emptyChunk(ChunkPos pos) {
        return new ProtoChunk(pos, UpgradeData.EMPTY, this.level, this.level.palettedContainerFactory(), null);
    }

    private void askForCorners() {
        this.before = this.vanadium.generation().progress(Step.REFERENCES);
        for (Corner corner : this.requireSearch().join()) {
            this.chunks.add(new RemoteChunk(this.level, corner.corner));
        }
        Reflection.set(STRUCTURE_MANAGER, this.level, this.noted);
        this.chunks.forEach(RemoteChunk::askForTerrain);
    }

    private void checkCorner(Corner corner) {
        ChunkPos.rangeClosed(corner.corner, COMPARED_RADIUS).forEach(this::checkReferences);

        long source = corner.source.pack();
        check(this.chunkAt(corner.corner).getReferencesForStructure(corner.structure).contains(source),
                () -> "the chunk " + corner.corner + " doesn't refer to the structure at " + corner.source);
        ChunkPos besideX = new ChunkPos(corner.corner.x() + corner.direction, corner.corner.z());
        ChunkPos besideZ = new ChunkPos(corner.corner.x(), corner.corner.z() - 1);
        for (ChunkPos beside : List.of(besideX, besideZ)) {
            check(!this.chunkAt(beside).getReferencesForStructure(corner.structure).contains(source),
                    () -> "the chunk " + beside + " refers to the structure at " + corner.source
                            + ", which ends before it");
        }
    }

    /** With those that vanilla's method adds to an empty chunk, from the same chunks around it. */
    private void checkReferences(ChunkPos pos) {
        ChunkMap chunkMap = this.level.getChunkSource().chunkMap;
        StaticCache2D<GenerationChunkHolder> around = StaticCache2D.create(pos.x(), pos.z(), RANGE, (x, z) ->
                Objects.requireNonNull(chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(x, z)),
                        "a chunk nearby is gone"));
        ProtoChunk expected = this.emptyChunk(pos);
        WorldGenRegion region = new WorldGenRegion(this.level, around,
                ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.STRUCTURE_REFERENCES), expected);
        this.level.getChunkSource().getGenerator().createReferences(region, this.original.forWorldGenRegion(region),
                expected);

        ChunkAccess actual = this.chunkAt(pos);
        // The saved arrays have the order of the sets, and the lists that of the structures.
        check(this.saved(actual).equals(this.saved(expected)), () -> "the chunk " + pos + " would be saved with "
                + this.saved(actual) + " and not with " + this.saved(expected));
        check(List.copyOf(actual.getAllReferences().keySet())
                        .equals(List.copyOf(expected.getAllReferences().keySet())),
                () -> "the chunk " + pos + " has its structures in another order");
        check(expected.getAllReferences().isEmpty() || this.noted.changed.contains(pos),
                () -> "the references of the chunk " + pos + " were not found by a worker");
    }

    private ChunkAccess chunkAt(ChunkPos pos) {
        GenerationChunkHolder holder = this.level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(pos.pack());
        ChunkAccess chunk = holder == null ? null
                : holder.getChunkIfPresentUnchecked(ChunkStatus.STRUCTURE_REFERENCES);
        return Objects.requireNonNull(chunk, () -> "the chunk " + pos + " has no references");
    }

    /** As in the chunk's file. */
    private CompoundTag saved(ChunkAccess chunk) {
        return Reflection.call(PACK_STRUCTURES, null, StructurePieceSerializationContext.fromLevel(this.level),
                chunk.getPos(), Map.of(), chunk.getAllReferences());
    }

    private void checkTurns() {
        Progress earlier = Objects.requireNonNull(this.before, "no chunk was asked for");
        Progress now = this.vanadium.generation().progress(Step.REFERENCES);
        check(now.submitted() - earlier.submitted() >= (long) this.chunks.size() * COMPARED_CHUNKS,
                "not every chunk's references were a worker's");
        check(now.handedOver() == 0, "Minecraft's threads got a search for references");
        check(!this.noted.wasOnWorker.get(), "a worker added references to a chunk");
    }
}
