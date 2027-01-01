package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Neighbouring chunks that are generated together share the settings of the chunks that their caves start in, and get
 * the same blocks as chunks that look up every biome themselves.
 *
 * <p>The chunks are two pairs, one in the west and one in the east. The chunks of a pair share most of their sources.
 */
final class CarverChecks {
    /** In chunks from the origin. {@link OverworldChecks} stays near x = 0. */
    private static final int DISTANCE = 2500;
    private static final int PLACE_SPACING = 16;
    private static final int MAX_PLACES = 512;
    private static final int CHUNKS = 4;

    /** Vanilla's, in chunks from the carved chunk to where a cave starts. */
    private static final int CARVER_RANGE = 8;

    private static final int THREADS = 4;

    private static final Duration SEARCH_LIMIT = Duration.ofSeconds(120);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(60);
    private static final Duration THREAD_LIMIT = Duration.ofSeconds(30);

    /** In no level. It is built without a region, which makes vanilla look up the biome of every source. */
    private static final class UncachedChunk extends ProtoChunk {
        /** Air and fluids below y = 0, where only carvers set any after the noise. */
        private int carvedWrites;

        UncachedChunk(ServerLevel level, ChunkPos pos) {
            super(pos, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
        }

        @Override
        public @Nullable BlockState setBlockState(BlockPos pos, BlockState state, int flags) {
            if (pos.getY() < 0 && (state.isAir() || !state.getFluidState().isEmpty())) {
                this.carvedWrites++;
            }
            return super.setBlockState(pos, state, flags);
        }
    }

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final OverworldReference reference;

    /** The western and the eastern chunk of the first pair, then those of the second. */
    private final List<RemoteChunk> chunks = new ArrayList<>();
    private final List<UncachedChunk> expected = new ArrayList<>();
    private final List<CompletableFuture<ChunkAccess>> building = new ArrayList<>();

    /** How many places have been looked at for the pair that is searched. */
    private int triedPlaces;

    CarverChecks(ServerLevel level) {
        this.level = level;
        this.generator = level.getChunkSource().getGenerator();
        this.randomState = level.getChunkSource().randomState();
        this.reference = new OverworldReference(level);
    }

    /** Also of chunks that have none left. */
    void removeTickets() {
        this.chunks.forEach(RemoteChunk::removeTickets);
    }

    void schedule(TickedChecks checks) {
        checks.then("carvers: nobody waits for another's settings", this::checkSharing);
        checks.await("carvers: find two pairs with carver writes in the uncached terrain", SEARCH_LIMIT,
                this::findPlaces);
        checks.then("carvers: generate neighbours together", () ->
                this.chunks.forEach(RemoteChunk::askForTerrain));
        checks.await("carvers: the neighbours are there", GENERATION_LIMIT, () -> {
            boolean areThere = true;
            for (RemoteChunk chunk : this.chunks) {
                // All of them each time, because that also asks vanilla for those that come later.
                areThere &= chunk.terrain() != null;
            }
            return areThere;
        });
        checks.then("carvers: every source keeps the settings of its biome", this::checkSources);

        for (int i = 0; i < CHUNKS; i++) {
            int index = i;
            checks.then("carvers: every block is the same, chunk " + (i + 1) + " of " + CHUNKS,
                    () -> this.checkBlocks(index));
        }
        checks.then("carvers: remove the tickets", this::removeTickets);
        checks.await("carvers: the chunks are unloaded", UNLOAD_LIMIT, () ->
                this.chunks.stream().noneMatch(RemoteChunk::isPresent));
    }

    /** No thread passes the barrier before all are looking the settings up, so none may hold up another there. */
    @SuppressWarnings("deprecation") // The method whose publication the test races.
    private void checkSharing() {
        ChunkPos pos = new ChunkPos(0, 0);
        ProtoChunk source = new ProtoChunk(pos, UpgradeData.EMPTY, this.level, this.level.palettedContainerFactory(),
                null);
        BiomeGenerationSettings settings = this.settingsAt(this.uncachedBiomes(), pos);
        CyclicBarrier lookingUp = new CyclicBarrier(THREADS);
        Threads.runTogether(THREADS, THREAD_LIMIT, _ -> {
            BiomeGenerationSettings first = source.carverBiome(() -> {
                Threads.await(lookingUp);
                return settings;
            });
            check(first == settings, "a thread got other settings than it looked up");
            check(source.carverBiome(CarverChecks::lookedUpAgain) == settings, "the chunk has other settings");
        });
    }

    private static BiomeGenerationSettings lookedUpAgain() {
        throw new AssertionError("the settings of a source were looked up again");
    }

    /** A cave in the noise can leave nothing for a carver to cut. Test the reference pair before keeping it. */
    private boolean findPlaces() {
        if (!this.building.isEmpty()) {
            if (!this.areBuilt()) {
                return false;
            }
            this.building.clear();
            UncachedChunk west = this.expected.get(this.chunks.size());
            UncachedChunk east = this.expected.getLast();
            if (west.carvedWrites > 0 && east.carvedWrites > 0) {
                this.chunks.add(new RemoteChunk(this.level, west.getPos()));
                this.chunks.add(new RemoteChunk(this.level, east.getPos()));
                this.triedPlaces = 0;
                return this.chunks.size() == CHUNKS;
            }

            this.expected.removeLast();
            this.expected.removeLast();
        }

        check(this.triedPlaces < MAX_PLACES, "no place is suitable to compare the caves at");
        int x = this.chunks.isEmpty() ? -DISTANCE : DISTANCE;
        int z = (this.triedPlaces - MAX_PLACES / 2) * PLACE_SPACING;
        this.triedPlaces++;

        ChunkPos west = new ChunkPos(x, z);
        ChunkPos east = new ChunkPos(x + 1, z);
        if (!this.reference.isSuitable(west) || !this.reference.isSuitable(east)) {
            return false;
        }

        this.buildExpected(west, east);
        return false;
    }

    /** The jobs have filled all of them, and with what the biome source says. */
    @SuppressWarnings("deprecation")
    private void checkSources() {
        BiomeResolver biomes = this.uncachedBiomes();
        for (RemoteChunk carved : this.chunks) {
            for (int dx = -CARVER_RANGE; dx <= CARVER_RANGE; dx++) {
                for (int dz = -CARVER_RANGE; dz <= CARVER_RANGE; dz++) {
                    ChunkPos pos = new ChunkPos(carved.pos().x() + dx, carved.pos().z() + dz);
                    ChunkHolder holder = this.level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(pos.pack());
                    ChunkAccess source = holder == null ? null : holder.getLatestChunk();
                    check(source != null, () -> "the source " + pos + " is gone in spite of the ticket");
                    check(source.carverBiome(CarverChecks::lookedUpAgain) == this.settingsAt(biomes, pos),
                            () -> "the source " + pos + " has the settings of another biome");
                }
            }
        }
    }

    /** What {@code NoiseBasedChunkGenerator} looks up for a source. */
    @SuppressWarnings("deprecation")
    private BiomeGenerationSettings settingsAt(BiomeResolver biomes, ChunkPos pos) {
        return this.generator.getBiomeGenerationSettings(biomes.getNoiseBiome(
                QuartPos.fromBlock(pos.getMinBlockX()), 0, QuartPos.fromBlock(pos.getMinBlockZ())));
    }

    private BiomeResolver uncachedBiomes() {
        return this.generator.getBiomeSource().createUncachedResolver(this.randomState);
    }

    private void buildExpected(ChunkPos west, ChunkPos east) {
        BiomeManager biomes = new BiomeManager(this.uncachedBiomes(),
                BiomeManager.obfuscateSeed(this.level.getSeed()));
        for (ChunkPos pos : List.of(west, east)) {
            UncachedChunk chunk = new UncachedChunk(this.level, pos);
            chunk.setPersistedStatus(ChunkStatus.BIOMES);
            this.expected.add(chunk);
            this.building.add(this.generator.buildTerrain(chunk, Blender.empty(), this.randomState,
                    new NoStructures(this.level), biomes, null, this.generator.getBiomeSource().possibleBiomes()));
        }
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

    private void checkBlocks(int index) {
        UncachedChunk uncached = this.expected.get(index);
        check(uncached.carvedWrites > 0,
                () -> "nothing was carved in the chunk " + uncached.getPos() + ", so this proves nothing");
        ChunkAccess actual = this.chunks.get(index).terrain();
        check(actual != null, "a chunk is gone in spite of its ticket");

        ChunkPos pos = uncached.getPos();
        for (BlockPos block : BlockPos.betweenClosed(pos.getMinBlockX(), uncached.getMinY(), pos.getMinBlockZ(),
                pos.getMaxBlockX(), uncached.getMaxY(), pos.getMaxBlockZ())) {
            BlockState expectedState = uncached.getBlockState(block);
            BlockState state = actual.getBlockState(block);
            check(state == expectedState,
                    () -> "there is " + state + " at " + block + " and not " + expectedState);
        }
    }
}
