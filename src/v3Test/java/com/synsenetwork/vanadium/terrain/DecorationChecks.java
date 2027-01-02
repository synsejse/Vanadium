package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.decoration.OreAssembly;
import com.synsenetwork.vanadium.decoration.OreCatalogue;
import com.synsenetwork.vanadium.decoration.OreCatalogueAccess;
import com.synsenetwork.vanadium.decoration.OreLayer;
import com.synsenetwork.vanadium.decoration.OreLayerAccess;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.placement.CavePlacements;
import net.minecraft.data.worldgen.placement.MiscOverworldPlacements;
import net.minecraft.data.worldgen.placement.OrePlacements;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The ores of new chunks follow from the seed and their own terrain: another thread decides the same ones, they wait
 * outside the blocks until the chunk gets its features, and vanilla adds none of its own. The finished chunks come
 * back from the disk as they were.
 *
 * <p>The chunks are two pairs on both sides of x = 0, one in the south and one in the north. The second pair is saved
 * and loaded between its terrain and its features. Nothing in the chunks ticks.
 */
final class DecorationChecks {
    /** In chunks from the origin. {@link OverworldChecks} begins further out. */
    private static final int DISTANCE = 600;

    private static final int CHUNKS = 4;

    /** The index of the first chunk of the pair that is loaded again before its features. */
    private static final int RELOADED = 2;

    /**
     * Vanilla places these only as ores that may touch air. So they don't depend on what the features of a neighbour
     * have opened or filled in a chunk that had to be loaded. Fossils contain coal and diamonds.
     */
    private static final Set<Block> WATCHED = Set.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE, Blocks.COPPER_ORE,
            Blocks.DEEPSLATE_COPPER_ORE, Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE);

    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration STORAGE_LIMIT = Duration.ofSeconds(60);

    private static final Field PENDING_UNLOADS = Reflection.field(ChunkMap.class, "pendingUnloads");

    private final ServerLevel level;
    private final ChunkGenerator generator;

    /** The western and the eastern chunk of the southern pair, then those of the northern one. */
    private final List<RemoteChunk> chunks = new ArrayList<>();

    /** Of each chunk: its blocks after the terrain, the ores decided then, and its blocks when it was full. */
    private final List<BlockState[]> terrains = new ArrayList<>();
    private final List<Map<BlockPos, BlockState>> ores = new ArrayList<>();
    private final List<BlockState[]> finished = new ArrayList<>();

    /** What the storage has been given until now is on the disk once this is done. */
    private @Nullable CompletableFuture<Void> written;

    DecorationChecks(ServerLevel level) {
        this.level = level;
        this.generator = level.getChunkSource().getGenerator();
        for (int z : new int[] {DISTANCE, -DISTANCE}) {
            this.chunks.add(new RemoteChunk(level, new ChunkPos(-1, z)));
            this.chunks.add(new RemoteChunk(level, new ChunkPos(0, z)));
        }
        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.chunks.forEach(remote -> remote.noteUnload(chunk)));
    }

    /** Also of chunks that have none left. */
    void removeTickets() {
        this.chunks.forEach(RemoteChunk::removeTickets);
    }

    void schedule(TickedChecks checks) {
        this.scheduleTerrain(checks);
        this.scheduleReloadedTerrain(checks);
        this.scheduleFeatures(checks);
        this.scheduleReload(checks);
        checks.then("decoration: remove the last tickets", this::removeTickets);
        checks.await("decoration: the chunks are unloaded again", STORAGE_LIMIT, () ->
                this.chunks.stream().allMatch(RemoteChunk::isUnloaded));
    }

    /** The ores are decided with the terrain and are not in it. */
    private void scheduleTerrain(TickedChecks checks) {
        checks.then("decoration: ask for the terrain", () -> this.chunks.forEach(RemoteChunk::askForTerrain));
        checks.await("decoration: the terrain is there", GENERATION_LIMIT, () -> this.areAtTerrain(0));
        checks.then("decoration: the ores are ours and the rest is vanilla's", this::checkCatalogue);
        this.forEachChunk(checks, "decoration: another thread decides the same ores", this::rememberOres);
        checks.then("decoration: veins cross the borders", this::checkBorders);
    }

    /** A save between the two steps has vanilla's terrain, and the ores are decided again. */
    private void scheduleReloadedTerrain(TickedChecks checks) {
        checks.then("decoration: remove a pair without features", () -> {
            for (int i = RELOADED; i < CHUNKS; i++) {
                this.chunks.get(i).removeTickets();
            }
        });
        checks.await("decoration: the pair is unloaded", STORAGE_LIMIT, this::isPairGone);
        this.scheduleWrite(checks, "decoration: the pair is written");

        checks.then("decoration: ask for the pair's terrain again", () -> {
            for (int i = RELOADED; i < CHUNKS; i++) {
                this.chunks.get(i).askForTerrain();
            }
        });
        checks.await("decoration: the pair's terrain is back", GENERATION_LIMIT, () -> this.areAtTerrain(RELOADED));
        checks.then("decoration: no ores were saved with the terrain", () -> {
            for (int i = RELOADED; i < CHUNKS; i++) {
                ChunkAccess chunk = this.requireTerrain(i);
                check(((OreLayerAccess) chunk).vanadium$oreLayer() == null,
                        () -> "the chunk " + chunk.getPos() + " was not loaded from the disk");
                checkSame(chunk, this.terrains.get(i));
            }
        });
    }

    /** Each chunk has the ores that were decided for it and no others. */
    private void scheduleFeatures(TickedChecks checks) {
        checks.then("decoration: ask for full chunks", () -> this.chunks.forEach(RemoteChunk::askForFull));
        checks.await("decoration: the full chunks are there", GENERATION_LIMIT, this::areFull);
        this.forEachChunk(checks, "decoration: the ores are placed once", this::checkPlaced);
    }

    private void scheduleReload(TickedChecks checks) {
        checks.then("decoration: remove the tickets", this::removeTickets);
        checks.await("decoration: the chunks are unloaded", STORAGE_LIMIT, () ->
                this.chunks.stream().allMatch(RemoteChunk::isUnloaded));
        this.scheduleWrite(checks, "decoration: the chunks are written");

        checks.then("decoration: ask for the chunks again", () -> this.chunks.forEach(RemoteChunk::askForFull));
        checks.await("decoration: the chunks are back", GENERATION_LIMIT, this::areFull);
        this.forEachChunk(checks, "decoration: loading adds no ores", index ->
                checkSame(this.chunks.get(index).requireFull(), this.finished.get(index)));
    }

    private void scheduleWrite(TickedChecks checks, String label) {
        checks.then(label + ", ask for it", () ->
                this.written = this.level.getChunkSource().chunkMap.synchronize(true));
        BooleanSupplier isWritten = () -> {
            CompletableFuture<Void> writing = Objects.requireNonNull(this.written, "nobody asked for it");
            if (!writing.isDone()) {
                return false;
            }
            // Throws what the storage has thrown.
            writing.join();
            return true;
        };
        checks.await(label, STORAGE_LIMIT, isWritten);
    }

    /** One chunk per tick, so that no tick takes long. */
    private void forEachChunk(TickedChecks checks, String label, IntConsumer action) {
        for (int i = 0; i < CHUNKS; i++) {
            int index = i;
            checks.then(label + ", chunk " + (i + 1) + " of " + CHUNKS, () -> action.accept(index));
        }
    }

    /** @param first the index of the first chunk that is asked */
    private boolean areAtTerrain(int first) {
        boolean areThere = true;
        for (int i = first; i < CHUNKS; i++) {
            // All of them each time, because that also asks vanilla for those that come later.
            areThere &= this.chunks.get(i).terrain() != null;
        }
        return areThere;
    }

    private ChunkAccess requireTerrain(int index) {
        ChunkAccess chunk = this.chunks.get(index).terrain();
        check(chunk != null, () -> this.chunks.get(index) + " is gone in spite of its ticket");
        check(chunk.getPersistedStatus() == ChunkStatus.TERRAIN,
                () -> this.chunks.get(index) + " is at the step " + chunk.getPersistedStatus());
        return chunk;
    }

    private boolean areFull() {
        boolean areFull = true;
        for (RemoteChunk chunk : this.chunks) {
            areFull &= chunk.full() != null;
        }
        return areFull;
    }

    /** Until vanilla has let go of a chunk it may take the same object back, with the ores. */
    private boolean isPairGone() {
        Long2ObjectMap<ChunkHolder> pending = Reflection.get(PENDING_UNLOADS, this.level.getChunkSource().chunkMap);
        for (int i = RELOADED; i < CHUNKS; i++) {
            RemoteChunk chunk = this.chunks.get(i);
            if (chunk.isPresent() || pending.containsKey(chunk.pos().pack())) {
                return false;
            }
        }
        return true;
    }

    /** The generator has it since its first terrain. */
    private OreCatalogue catalogue() {
        return ((OreCatalogueAccess) this.generator).vanadium$oreCatalogue(this.level);
    }

    private void checkCatalogue() {
        for (ResourceKey<PlacedFeature> ore : List.of(OrePlacements.ORE_DIRT, OrePlacements.ORE_GRANITE_LOWER,
                OrePlacements.ORE_COAL_LOWER, OrePlacements.ORE_IRON_UPPER, OrePlacements.ORE_GOLD_LOWER,
                OrePlacements.ORE_REDSTONE, OrePlacements.ORE_DIAMOND_LARGE, OrePlacements.ORE_LAPIS_BURIED,
                OrePlacements.ORE_COPPER, OrePlacements.ORE_EMERALD, OrePlacements.ORE_CLAY)) {
            check(this.isOurs(ore), () -> "vanilla places " + ore.identifier());
        }
        for (ResourceKey<PlacedFeature> feature : List.of(OrePlacements.ORE_INFESTED,
                CavePlacements.UNDERWATER_MAGMA, MiscOverworldPlacements.DISK_SAND)) {
            check(!this.isOurs(feature), () -> "nobody places " + feature.identifier());
        }
    }

    private boolean isOurs(ResourceKey<PlacedFeature> key) {
        Registry<PlacedFeature> features = this.level.registryAccess().lookupOrThrow(Registries.PLACED_FEATURE);
        return this.catalogue().owns(features.getOrThrow(key).value());
    }

    /** What the worker has decided, against the biomes from their source instead of the chunks around. */
    private void rememberOres(int index) {
        ChunkAccess chunk = this.requireTerrain(index);
        OreLayer layer = ((OreLayerAccess) chunk).vanadium$oreLayer();
        check(layer != null, () -> "no ores were decided with the terrain of " + chunk.getPos());
        check(layer.size() > 0, () -> "there are no ores for " + chunk.getPos());

        Map<BlockPos, BlockState> decided = changes(chunk, layer);
        OreAssembly again = new OreAssembly(this.level, this.generator, this.catalogue(),
                this.generator.getBiomeSource()
                        .createUncachedResolver(this.level.getChunkSource().randomState())::getNoiseBiome);
        check(decided.equals(changes(chunk, again.assemble(chunk))),
                () -> "the ores of " + chunk.getPos() + " can't be repeated");

        this.ores.add(decided);
        this.terrains.add(blocks(chunk));
    }

    /** The ores by position. Each replaces what the terrain still has there. */
    private static Map<BlockPos, BlockState> changes(ChunkAccess chunk, OreLayer layer) {
        Map<BlockPos, BlockState> changes = new HashMap<>();
        layer.forEach((x, y, z, before, after) -> {
            BlockPos pos = chunk.getPos().getBlockAt(x, y, z);
            check(chunk.getBlockState(pos) == before, () -> "the terrain at " + pos + " is not " + before);
            changes.put(pos, after);
        });
        return changes;
    }

    /** The same ore on both sides, without a write from one chunk into the other. */
    private void checkBorders() {
        for (int west = 0; west < CHUNKS; west += 2) {
            Map<BlockPos, BlockState> eastern = this.ores.get(west + 1);
            int crossings = 0;
            for (Map.Entry<BlockPos, BlockState> ore : this.ores.get(west).entrySet()) {
                crossings += eastern.get(ore.getKey().east()) == ore.getValue() ? 1 : 0;
            }
            RemoteChunk chunk = this.chunks.get(west);
            check(crossings > 0, () -> "no vein leaves " + chunk + " to the east");
        }
    }

    /**
     * Other features may replace ores later, so not all are left. But if vanilla's had run, too, or a neighbour's had
     * reached in here, there would be some in other places.
     */
    private void checkPlaced(int index) {
        ChunkAccess chunk = this.chunks.get(index).requireFull();
        Map<BlockPos, BlockState> decided = this.ores.get(index);
        BlockState[] terrain = this.terrains.get(index);
        BlockState[] blocks = blocks(chunk);

        int placed = 0;
        int block = 0;
        for (BlockPos pos : positions(chunk)) {
            BlockState actual = blocks[block];
            BlockState before = terrain[block];
            BlockState ore = decided.get(pos);
            block++;
            placed += actual == ore ? 1 : 0;
            check(!WATCHED.contains(actual.getBlock()) || actual == ore || actual == before,
                    () -> "there is " + actual + " at " + pos + ", where " + ore + " was decided on " + before);
        }

        int placedOres = placed;
        check(placed > decided.size() / 2, () -> "only " + placedOres + " of " + decided.size() + " ores are in "
                + chunk.getPos());
        this.finished.add(blocks);
    }

    /** All blocks of the chunk, in the order of {@link #positions}. */
    private static BlockState[] blocks(ChunkAccess chunk) {
        List<BlockState> blocks = new ArrayList<>();
        for (BlockPos pos : positions(chunk)) {
            blocks.add(chunk.getBlockState(pos));
        }
        return blocks.toArray(BlockState[]::new);
    }

    private static void checkSame(ChunkAccess chunk, BlockState[] expected) {
        int index = 0;
        for (BlockPos pos : positions(chunk)) {
            BlockState before = expected[index++];
            BlockState actual = chunk.getBlockState(pos);
            check(actual == before, () -> "there is " + actual + " at " + pos + ", where " + before + " was");
        }
    }

    private static Iterable<BlockPos> positions(ChunkAccess chunk) {
        ChunkPos pos = chunk.getPos();
        return BlockPos.betweenClosed(pos.getMinBlockX(), chunk.getMinY(), pos.getMinBlockZ(),
                pos.getMaxBlockX(), chunk.getMaxY(), pos.getMaxBlockZ());
    }
}
