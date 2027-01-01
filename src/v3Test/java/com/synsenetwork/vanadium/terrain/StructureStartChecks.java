package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.turn.WorkerTurns;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.EndCityStructure;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * While a worker is held in the middle of one village's chunk, another village far away is created, announced and
 * built. Both have the pieces that vanilla's code gives them on one thread, also after they come back from the disk.
 * Before that, all kinds of structures that workers create are put together by several threads from cold templates.
 */
final class StructureStartChecks {
    private static final int THREADS = 4;

    /** Of each structure, in chunks. On both sides of zero. */
    private static final int PLACES = 4;
    private static final int PLACE_SPACING = 211;

    /** In chunks. In no other check's way. */
    private static final int VILLAGES_X = 3200;
    private static final int VILLAGES_Z = -3200;
    private static final int MAX_SEARCHED_VILLAGES = 400;

    /** In cells of the villages' grid. Farther than a full chunk needs others. */
    private static final int VILLAGE_DISTANCE = 4;

    private static final Duration COMPARISON_LIMIT = Duration.ofSeconds(300);
    private static final Duration SEARCH_LIMIT = Duration.ofSeconds(120);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(60);

    private static final Field STRUCTURE_MANAGER = Reflection.field(ServerLevel.class, "structureManager");
    private static final Field STRUCTURE_CHECK = Reflection.field(StructureManager.class, "structureCheck");
    private static final Field STORAGE = Reflection.field(MinecraftServer.class, "storageSource");

    /** The structure and what one thread makes of it at its place. */
    private record Village(Structure structure, ChunkPos pos, CompoundTag start) {
    }

    /** The level's own, which keeps the thread that has created the first village until it is released. */
    private static final class HeldStructures extends StructureManager {
        private final ChunkPos heldPos;
        private final ChunkPos otherPos;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicBoolean wasHeldOnWorker = new AtomicBoolean();
        private final AtomicBoolean wasOtherOnWorker = new AtomicBoolean();

        HeldStructures(ServerLevel level, StructureCheck known, ChunkPos heldPos, ChunkPos otherPos) {
            super(level, level.getServer().getWorldGenSettings().options(), known);
            this.heldPos = heldPos;
            this.otherPos = otherPos;
        }

        @Override
        public void setStartForStructure(Structure structure, StructureStart start, StructureAccess chunk) {
            ChunkPos pos = ((ChunkAccess) chunk).getPos();
            if (pos.equals(this.otherPos)) {
                this.wasOtherOnWorker.set(WorkerTurns.isWorker());
            } else if (pos.equals(this.heldPos)) {
                this.wasHeldOnWorker.set(WorkerTurns.isWorker());
                this.entered.countDown();
                this.awaitRelease();
            }
            super.setStartForStructure(structure, start, chunk);
        }

        /** Longer than the step that it is held for. */
        private void awaitRelease() {
            try {
                check(this.released.await(2 * GENERATION_LIMIT.toSeconds(), TimeUnit.SECONDS),
                        "the held structure was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held structure was interrupted", e);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final VanadiumServer vanadium;
    private final StructureManager original;
    private final Holder<StructureSet> villageSet;
    private final RandomSpreadStructurePlacement villagePlacement;

    /** What the next step waits for. */
    private @Nullable CompletableFuture<Void> running;

    /** The held one and the other, once they are found. */
    private final List<Village> villages = new ArrayList<>();
    private final List<RemoteChunk> chunks = new ArrayList<>();
    private @Nullable HeldStructures hold;

    StructureStartChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        this.original = this.level.structureManager();
        this.villageSet = server.registryAccess().lookupOrThrow(Registries.STRUCTURE_SET)
                .getOrThrow(BuiltinStructureSets.VILLAGES);
        this.villagePlacement = (RandomSpreadStructurePlacement) this.villageSet.value().placement();
        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.chunks.forEach(remote -> remote.noteUnload(chunk)));
    }

    /** Lets the worker and the chunks go, also after a failure. Calling it again does nothing. */
    void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
            Reflection.set(STRUCTURE_MANAGER, this.level, this.original);
        }
        this.chunks.forEach(RemoteChunk::removeTickets);
    }

    void schedule(TickedChecks checks) {
        checks.then("starts: create all kinds of structures together", () -> this.run(this::compareTogether));
        this.awaitRunning(checks, "starts: all of them are the same as one after the other", COMPARISON_LIMIT);

        checks.then("starts: look for two villages", () -> this.run(this::findVillages));
        this.awaitRunning(checks, "starts: the villages are found", SEARCH_LIMIT);
        checks.then("starts: hold the first one", this::holdFirst);
        checks.await("starts: a worker is in the middle of it", GENERATION_LIMIT, () ->
                this.requireHold().entered.getCount() == 0);
        checks.then("starts: ask for the other one", () -> this.chunks.get(1).askForFull());
        checks.await("starts: the other one is there", GENERATION_LIMIT, () -> this.chunks.get(1).full() != null);
        checks.then("starts: only the first one still waits", this::checkOverlap);

        checks.then("starts: release it", () -> this.requireHold().released.countDown());
        checks.await("starts: the first one is there", GENERATION_LIMIT, () -> this.chunks.get(0).full() != null);
        checks.then("starts: both are vanilla's and announced", () -> {
            check(this.requireHold().wasHeldOnWorker.get(), "the first village was not created by a worker");
            check(this.vanadium.generation().progress(Step.STRUCTURES).handedOver() == 0,
                    "Minecraft's threads got a structure");
            Reflection.set(STRUCTURE_MANAGER, this.level, this.original);
            for (int i = 0; i < this.villages.size(); i++) {
                this.checkVillage(i, this.villages.get(i).start);
                this.checkAnnounced(this.villages.get(i));
            }
        });

        this.scheduleUnload(checks, "save them");
        checks.then("starts: load them again", () -> this.chunks.forEach(RemoteChunk::askForFull));
        checks.await("starts: both are there again", GENERATION_LIMIT, () -> {
            boolean areFull = true;
            for (RemoteChunk chunk : this.chunks) {
                areFull &= chunk.full() != null;
            }
            return areFull;
        });
        checks.then("starts: both have come back whole", () -> {
            for (int i = 0; i < this.villages.size(); i++) {
                this.checkVillage(i, this.reloaded(this.villages.get(i)));
            }
        });
        this.scheduleUnload(checks, "remove them");
    }

    private void scheduleUnload(TickedChecks checks, String purpose) {
        checks.then("starts: remove the tickets to " + purpose, () ->
                this.chunks.forEach(RemoteChunk::removeTickets));
        checks.await("starts: the chunks are unloaded to " + purpose, UNLOAD_LIMIT, () ->
                this.chunks.stream().allMatch(RemoteChunk::isUnloaded));
    }

    /** On a thread of its own, so that the server goes on. */
    private void run(Runnable action) {
        this.running = CompletableFuture.runAsync(action,
                command -> Thread.ofPlatform().daemon().name("structure start checks").start(command));
    }

    private void awaitRunning(TickedChecks checks, String label, Duration limit) {
        checks.await(label, limit, () -> {
            CompletableFuture<Void> current = Objects.requireNonNull(this.running, "nothing was started");
            if (!current.isDone()) {
                return false;
            }
            current.join();
            return true;
        });
    }

    private HeldStructures requireHold() {
        return Objects.requireNonNull(this.hold, "nothing was held");
    }

    /**
     * Each thread creates all structures and begins at another place. They load the templates and look through them
     * together, because these are not the server's and nobody has used them before.
     */
    private void compareTogether() {
        List<Holder.Reference<Structure>> structures = this.server.registryAccess()
                .lookupOrThrow(Registries.STRUCTURE).listElements()
                .filter(structure -> !(structure.value() instanceof EndCityStructure)).toList();
        StructureTemplateManager known = this.server.getStructureTemplateManager();
        List<List<CompoundTag>> expected = new ArrayList<>();
        int valid = 0;
        for (Holder<Structure> structure : structures) {
            List<CompoundTag> starts = new ArrayList<>();
            for (int i = 0; i < PLACES; i++) {
                StructureStart start = this.generateAnywhere(structure, place(i), known);
                valid += start.isValid() ? 1 : 0;
                starts.add(this.tag(start, place(i), known));
            }
            expected.add(starts);
        }
        // Some refuse places for their height or their surroundings, but most don't.
        check(valid > structures.size(), "too few structures could be created to compare them");

        LevelStorageSource.LevelStorageAccess storage = Reflection.get(STORAGE, this.server);
        StructureTemplateManager cold = new StructureTemplateManager(this.server.getResourceManager(), storage,
                this.server.getFixerUpper(), this.server.registryAccess().lookupOrThrow(Registries.BLOCK));
        CyclicBarrier next = new CyclicBarrier(THREADS);
        Threads.runTogether(THREADS, COMPARISON_LIMIT, index -> {
            for (int i = 0; i < structures.size(); i++) {
                Holder<Structure> structure = structures.get(i);
                // So that all of them need the same cold templates.
                Threads.await(next);
                for (int j = 0; j < PLACES; j++) {
                    int placeIndex = (index + j) % PLACES;
                    CompoundTag start = this.tag(this.generateAnywhere(structure, place(placeIndex), cold),
                            place(placeIndex), cold);
                    check(start.equals(expected.get(i).get(placeIndex)), () -> structure.getRegisteredName()
                            + " created beside others is not the same at " + place(placeIndex));
                }
            }
        });
    }

    private static ChunkPos place(int index) {
        return new ChunkPos((index - PLACES / 2) * PLACE_SPACING, (PLACES / 2 - index) * PLACE_SPACING);
    }

    /** With the level's terrain, in any biome. */
    private StructureStart generateAnywhere(Holder<Structure> structure, ChunkPos pos,
            StructureTemplateManager templates) {
        ChunkGenerator generator = this.level.getChunkSource().getGenerator();
        RandomState randomState = this.level.getChunkSource().randomState();
        return structure.value().generate(structure, this.level.dimension(), this.level.registryAccess(), generator,
                generator.getBiomeSource(),
                randomState.createClimateSampler(SamplerContext.builder().enableCaches().build()), randomState,
                templates, this.level.getSeed(), pos, 0, this.level, _ -> true);
    }

    private CompoundTag tag(StructureStart start, ChunkPos pos, StructureTemplateManager templates) {
        return start.createTag(new StructurePieceSerializationContext(this.server.getResourceManager(),
                this.server.registryAccess(), templates), pos);
    }

    private void findVillages() {
        int firstCell = 0;
        while (this.villages.size() < 2) {
            firstCell = this.findVillage(firstCell) + VILLAGE_DISTANCE;
        }
    }

    /** By all of vanilla's step, on a chunk that is in no level. Returns the cell that it is in. */
    private int findVillage(int firstCell) {
        ChunkGeneratorStructureState state = this.level.getChunkSource().getGeneratorState();
        for (int cell = firstCell; cell < MAX_SEARCHED_VILLAGES; cell++) {
            ChunkPos pos = this.villagePlacement.getPotentialStructureChunk(this.level.getSeed(),
                    VILLAGES_X + cell * this.villagePlacement.spacing(), VILLAGES_Z);
            if (!this.villagePlacement.isStructureChunk(state, pos.x(), pos.z())) {
                continue;
            }

            ProtoChunk chunk = new ProtoChunk(pos, UpgradeData.EMPTY, this.level,
                    this.level.palettedContainerFactory(), null);
            this.level.getChunkSource().getGenerator().createStructures(this.level.registryAccess(), state,
                    this.original, chunk, this.server.getStructureTemplateManager(), this.level.dimension());
            for (StructureSet.StructureSelectionEntry entry : this.villageSet.value().structures()) {
                Structure structure = entry.structure().value();
                StructureStart start = chunk.getStartForStructure(structure);
                if (start != null && start.isValid()) {
                    this.villages.add(new Village(structure, pos,
                            this.tag(start, pos, this.server.getStructureTemplateManager())));
                    return cell;
                }
            }
        }
        throw new AssertionError("there are too few villages to compare");
    }

    private void holdFirst() {
        for (Village village : this.villages) {
            this.chunks.add(new RemoteChunk(this.level, village.pos));
        }
        HeldStructures held = new HeldStructures(this.level, Reflection.get(STRUCTURE_CHECK, this.original),
                this.villages.get(0).pos, this.villages.get(1).pos);
        this.hold = held;
        Reflection.set(STRUCTURE_MANAGER, this.level, held);
        this.chunks.getFirst().askForFull();
    }

    private void checkOverlap() {
        HeldStructures held = this.requireHold();
        check(held.wasOtherOnWorker.get(), "the other village was not created by a worker");
        ChunkHolder holder = this.level.getChunkSource().chunkMap
                .getUpdatingChunkIfPresent(held.heldPos.pack());
        ChunkStatus status = holder == null ? null : holder.getLatestStatus();
        check(status == null || status.isBefore(ChunkStatus.STRUCTURE_STARTS),
                () -> "the held village did not wait and its chunk is at the step " + status);
        check(this.vanadium.generation().progress(Step.STRUCTURES).outstanding() > 0,
                "no worker has a structure any more");
    }

    private void checkVillage(int index, CompoundTag expected) {
        Village village = this.villages.get(index);
        LevelChunk chunk = this.chunks.get(index).requireFull();
        StructureStart start = chunk.getStartForStructure(village.structure);
        check(start != null && start.isValid(), () -> "the village at " + village.pos + " is gone");
        check(this.tag(start, village.pos, this.server.getStructureTemplateManager()).equals(expected),
                () -> "the village at " + village.pos + " is not vanilla's");
        // Its own chunk is always inside its bounds, so the next step has seen it.
        check(chunk.getReferencesForStructure(village.structure).contains(village.pos.pack()),
                () -> "the chunk " + village.pos + " doesn't refer to its village");
    }

    /** Without the callback the level would only know that it has to load the chunk. */
    private void checkAnnounced(Village village) {
        StructureCheckResult known = this.original.checkStructurePresence(village.pos, village.structure,
                this.villagePlacement, false);
        check(known == StructureCheckResult.START_PRESENT,
                () -> "the level knows of the village at " + village.pos + " only " + known);
    }

    /** Vanilla measures pieces again when it loads them, so a saved start isn't quite what it was. */
    private CompoundTag reloaded(Village village) {
        StructureStart loaded = Objects.requireNonNull(StructureStart.loadStaticStart(
                StructurePieceSerializationContext.fromLevel(this.level), village.start, this.level.getSeed()));
        return this.tag(loaded, village.pos, this.server.getStructureTemplateManager());
    }
}
