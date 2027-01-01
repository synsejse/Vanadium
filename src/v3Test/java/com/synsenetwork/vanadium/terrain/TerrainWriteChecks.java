package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Progress;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.generation.TerrainStatesAccess;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The server's own generator writes the surface and the caves of a chunk as its owner, and makes the same chunk as
 * with vanilla's lock for every block. The chunks belong to no level, so nothing of them is left in the world.
 *
 * <p>Comes before all checks that generate something outside the Overworld.
 */
final class TerrainWriteChecks {
    /** On both sides of zero, and far enough from each other to have different caves. */
    private static final List<ChunkPos> PLACES = List.of(new ChunkPos(0, 0), new ChunkPos(-1, -1),
            new ChunkPos(120, -75), new ChunkPos(-340, 210), new ChunkPos(777, 512), new ChunkPos(-901, -640),
            new ChunkPos(1500, 33), new ChunkPos(-48, 1300));

    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration SETTLE_LIMIT = Duration.ofSeconds(30);
    private static final Duration THREAD_LIMIT = Duration.ofSeconds(30);

    private static final Field DETECTOR = Reflection.field(PalettedContainer.class, "threadingDetector");
    private static final Field DETECTOR_LOCK = Reflection.field(ThreadingDetector.class, "lock");

    /** Made by the real generator, and checks each block that is set after the noise. */
    private static final class OwnedChunk extends ProtoChunk {
        /** Mostly the surface's. Carvers only put some of it back. */
        private int solidWrites;

        /** Air and fluids below y = 0, where only carvers set any. */
        private int carvedWrites;

        OwnedChunk(ServerLevel level, ChunkPos pos) {
            super(pos, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
        }

        @Override
        public @Nullable BlockState setBlockState(BlockPos pos, BlockState state, int flags) {
            PalettedContainer<BlockState> states = this.getSection(this.getSectionIndex(pos.getY())).getStates();
            TerrainWrites writes = ((TerrainStatesAccess) states).vanadium$terrainWrites();
            check(writes != null && writes.isCallers(), () -> "a block is set without owning the chunk, at " + pos);
            check(isLocked(states), () -> "nothing keeps other threads out at " + pos);

            if (!state.isAir() && state.getFluidState().isEmpty()) {
                this.solidWrites++;
            } else if (pos.getY() < 0) {
                this.carvedWrites++;
            }
            // Would fail if it asked the detector, which is locked.
            return super.setBlockState(pos, state, flags);
        }
    }

    /** Gives up its section for each block, so that vanilla locks and unlocks the detector around it. */
    private static final class VanillaChunk extends ProtoChunk {
        VanillaChunk(ServerLevel level, ChunkPos pos) {
            super(pos, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
        }

        @Override
        public @Nullable BlockState setBlockState(BlockPos pos, BlockState state, int flags) {
            PalettedContainer<BlockState> states = this.getSection(this.getSectionIndex(pos.getY())).getStates();
            TerrainStatesAccess access = (TerrainStatesAccess) states;
            TerrainWrites writes = access.vanadium$terrainWrites();
            access.vanadium$setTerrainWrites(null);
            states.release();
            try {
                return super.setBlockState(pos, state, flags);
            } finally {
                states.acquire();
                access.vanadium$setTerrainWrites(writes);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final VanadiumServer vanadium;

    private final List<OwnedChunk> owned = new ArrayList<>();
    private final List<VanillaChunk> expected = new ArrayList<>();
    private final List<CompletableFuture<ChunkAccess>> building = new ArrayList<>();

    /** From {@link #build} on. */
    private Progress before;

    TerrainWriteChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
    }

    void schedule(TickedChecks checks) {
        checks.then("terrain writes: the fluids are there before the first chunk", this::checkFluids);
        checks.then("terrain writes: only the owner passes a detector", this::checkOwnership);

        checks.then("terrain writes: build chunks with and without an owner", this::build);
        checks.await("terrain writes: the chunks are built", GENERATION_LIMIT, this::areBuilt);
        checks.await("terrain writes: turns have built them", SETTLE_LIMIT, this::haveTurnsBuilt);
        checks.then("terrain writes: every chunk is vanilla's", this::checkSame);
    }

    /** In the Nether and the End nobody has asked for them, because nothing has been generated there. */
    private void checkFluids() {
        for (ServerLevel level : this.server.getAllLevels()) {
            String name = level.dimension().identifier().toString();
            check(level == this.level || level.getChunkSource().getLoadedChunksCount() == 0,
                    () -> name + " has chunks already, so this would prove nothing");
            ChunkGenerator generator = level.getChunkSource().getGenerator();
            if (generator instanceof NoiseBasedChunkGenerator) {
                Supplier<?> fluids = Reflection.get(
                        Reflection.field(NoiseBasedChunkGenerator.class, "globalFluidPicker"), generator);
                // Guava's only sign of it from outside.
                check(fluids.toString().contains("supplier that returned"),
                        () -> "the first chunks of " + name + " have to make the fluids: " + fluids);
            }
        }
    }

    private static boolean isLocked(PalettedContainer<BlockState> states) {
        Semaphore lock = Reflection.get(DETECTOR_LOCK, Reflection.get(DETECTOR, states));
        return lock.availablePermits() == 0;
    }

    /** The mixin locks for a thread without the section, for another one's section and for other chunks. */
    private void checkOwnership() {
        ProtoChunk chunk = this.emptyChunk();
        ProtoChunk other = this.emptyChunk();
        PalettedContainer<BlockState> states = chunk.getSection(0).getStates();
        checkLocks(states, "a section without an owner");

        TerrainWrites[] foreign = new TerrainWrites[1];
        Threads.runTogether(1, THREAD_LIMIT, index -> {
            try (TerrainWrites writes = TerrainWrites.begin(other)) {
                foreign[0] = writes;
            }
        });
        TerrainStatesAccess access = (TerrainStatesAccess) states;
        access.vanadium$setTerrainWrites(foreign[0]);
        checkLocks(states, "another thread's section");
        access.vanadium$setTerrainWrites(null);

        try (TerrainWrites _ = TerrainWrites.begin(chunk)) {
            for (LevelChunkSection section : chunk.getSections()) {
                check(isLocked(section.getStates()), "an owned section is open to other threads");
            }
            states.acquire();
            states.release();
            check(isLocked(states), "the owner has unlocked its section too early");
            checkLocks(other.getSection(0).getStates(), "a section of another chunk");
        }
        for (LevelChunkSection section : chunk.getSections()) {
            check(!isLocked(section.getStates()), "a section stays locked");
        }
    }

    private static void checkLocks(PalettedContainer<BlockState> states, String what) {
        check(!isLocked(states), () -> what + " is locked already");
        states.acquire();
        boolean isLocked = isLocked(states);
        states.release();
        check(isLocked, () -> what + " is not checked");
        check(!isLocked(states), () -> what + " stays locked");
    }

    private ProtoChunk emptyChunk() {
        return new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, this.level,
                this.level.palettedContainerFactory(), null);
    }

    private void build() {
        this.before = this.vanadium.generation().progress(Step.TERRAIN);
        for (ChunkPos pos : PLACES) {
            OwnedChunk ownedChunk = new OwnedChunk(this.level, pos);
            VanillaChunk vanillaChunk = new VanillaChunk(this.level, pos);
            this.owned.add(ownedChunk);
            this.expected.add(vanillaChunk);
            this.building.add(this.buildTerrain(ownedChunk));
            this.building.add(this.buildTerrain(vanillaChunk));
        }
    }

    /** What {@code ChunkStatusTasks.buildTerrain} asks for, with the biomes from their source instead of chunks. */
    private CompletableFuture<ChunkAccess> buildTerrain(ProtoChunk chunk) {
        chunk.setPersistedStatus(ChunkStatus.BIOMES);
        ChunkGenerator generator = this.level.getChunkSource().getGenerator();
        RandomState randomState = this.level.getChunkSource().randomState();
        BiomeManager biomes = new BiomeManager(generator.getBiomeSource().createUncachedResolver(randomState),
                BiomeManager.obfuscateSeed(this.level.getSeed()));
        return generator.buildTerrain(chunk, Blender.empty(), randomState, new NoStructures(this.level), biomes, null,
                generator.getBiomeSource().possibleBiomes());
    }

    /** Throws what a job has thrown. */
    private boolean areBuilt() {
        for (CompletableFuture<ChunkAccess> chunk : this.building) {
            if (!chunk.isDone()) {
                return false;
            }
            chunk.join();
        }
        return true;
    }

    /** A chunk is there shortly before its job counts as finished. */
    private boolean haveTurnsBuilt() {
        Progress now = this.vanadium.generation().progress(Step.TERRAIN);
        check(now.handedOver() == this.before.handedOver(), "Minecraft's threads got a job");
        return now.finished() - this.before.finished() >= this.building.size();
    }

    private void checkSame() {
        int solidWrites = 0;
        int carvedWrites = 0;
        for (int i = 0; i < PLACES.size(); i++) {
            OwnedChunk actual = this.owned.get(i);
            solidWrites += actual.solidWrites;
            carvedWrites += actual.carvedWrites;
            checkSame(actual, this.expected.get(i));
            for (LevelChunkSection section : actual.getSections()) {
                check(!isLocked(section.getStates())
                        && ((TerrainStatesAccess) section.getStates()).vanadium$terrainWrites() == null,
                        () -> "the chunk " + actual.getPos() + " still has an owner");
            }
        }
        check(solidWrites > 0, "no surface was built, so this proves nothing");
        check(carvedWrites > 0, "nothing was carved, so this proves nothing");
    }

    /** All that the step writes: the blocks with their palettes and counts, heights, and the fluids that will flow. */
    private static void checkSame(ChunkAccess actual, ChunkAccess expected) {
        ChunkPos pos = expected.getPos();
        for (int i = 0; i < expected.getSectionsCount(); i++) {
            int index = i;
            check(written(actual.getSection(i)).equals(written(expected.getSection(i))),
                    () -> "section " + index + " of the chunk " + pos + " is not vanilla's");
            check(actual.getSection(i).isRandomlyTickingBlocks() == expected.getSection(i).isRandomlyTickingBlocks()
                    && actual.getSection(i).isRandomlyTickingFluids()
                    == expected.getSection(i).isRandomlyTickingFluids(),
                    () -> "section " + index + " of the chunk " + pos + " ticks other blocks than vanilla's");
        }
        for (Heightmap.Types type : ChunkStatus.BIOMES.heightmapsAfter()) {
            check(Arrays.equals(actual.getOrCreateHeightmapUnprimed(type).getRawData(),
                    expected.getOrCreateHeightmapUnprimed(type).getRawData()),
                    () -> "the heights " + type + " of the chunk " + pos + " are not vanilla's");
        }
        check(Arrays.equals(actual.getPostProcessing(), expected.getPostProcessing()),
                () -> "other fluids than vanilla's will flow in the chunk " + pos);
    }

    private static ByteBuf written(LevelChunkSection section) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        section.write(buffer);
        return buffer;
    }
}
