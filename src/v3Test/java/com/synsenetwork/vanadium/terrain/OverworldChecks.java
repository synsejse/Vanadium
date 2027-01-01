package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Progress;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * New chunks of the Overworld, far from the spawn, come from turns and have vanilla's biomes and noise. Then vanilla
 * finishes them with features and light, and blocks that are changed in them survive an unload and a load.
 *
 * <p>The chunks are two pairs, one in the north and one in the south. Each pair has the border between the chunks -1
 * and 0 in its middle, so there are negative and positive coordinates on both axes. Nothing in them ticks, which is
 * why all of their blocks can be compared. In the end the changed blocks are put back.
 */
final class OverworldChecks {
    /** In chunks from the origin, to the south and to the north. */
    private static final int FIRST_PLACE = 1000;
    private static final int PLACE_SPACING = 16;

    /** To one side. Most are too close to where a structure could be. */
    private static final int MAX_PLACES = 512;

    private static final int PAIRS = 2;
    private static final int CHUNKS = 2 * PAIRS;

    /** The two chunks of a pair and all of their neighbours. */
    private static final int CHUNKS_AROUND_PAIR = 4 * 3;

    /** In blocks above the bottom of the world. */
    private static final int MARKER_HEIGHT = 20;

    /** Without effects on the blocks around it or on what was there. */
    private static final int PLACE_FLAGS = Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;

    private static final int FULL_LIGHT = 15;

    private static final Duration SEARCH_LIMIT = Duration.ofSeconds(120);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration STORAGE_LIMIT = Duration.ofSeconds(60);
    private static final Duration SETTLE_LIMIT = Duration.ofSeconds(30);

    private record Edit(BlockPos pos, BlockState before, BlockState placed) {
    }

    private final ServerLevel level;
    private final VanadiumServer vanadium;
    private final OverworldReference reference;

    /** The western and the eastern chunk of the first pair, then those of the second. */
    private final List<RemoteChunk> chunks = new ArrayList<>();

    /** How many places have been looked at for the pair that is searched. */
    private int triedPlaces;

    /** From {@link #askForTerrain} on. */
    private Progress biomesBefore;
    private Progress terrainBefore;

    /** All blocks of each chunk, before and after the edits. */
    private final List<BlockState[]> generated = new ArrayList<>();
    private final List<BlockState[]> edited = new ArrayList<>();

    private final List<Edit> edits = new ArrayList<>();

    /** In the western chunk of each pair, at its border and in the open. */
    private final List<BlockPos> lamps = new ArrayList<>();

    /** What the storage has been given until now is on the disk once this is done. */
    private @Nullable CompletableFuture<Void> written;

    OverworldChecks(ServerLevel level) {
        this.level = level;
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        this.reference = new OverworldReference(level);

        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.chunks.forEach(remote -> remote.noteUnload(chunk)));
    }

    /** Also of chunks that have none left. */
    void removeTickets() {
        this.chunks.forEach(RemoteChunk::removeTickets);
    }

    void schedule(TickedChecks checks) {
        checks.await("terrain: find two places far from everything", SEARCH_LIMIT, this::findPlaces);
        this.scheduleTerrain(checks);
        this.scheduleFull(checks);
        this.scheduleReload(checks);

        checks.then("terrain: put the blocks back", this::undoEdits);
        checks.then("terrain: remove the last tickets", this::removeTickets);
        checks.await("terrain: the chunks are unloaded again", STORAGE_LIMIT, this::areUnloaded);
    }

    /** The biomes and the noise come from turns and are vanilla's. */
    private void scheduleTerrain(TickedChecks checks) {
        checks.then("terrain: ask for the noise", this::askForTerrain);
        checks.await("terrain: the noise is there", GENERATION_LIMIT, () -> {
            boolean isThere = true;
            for (RemoteChunk chunk : this.chunks) {
                // All of them each time, because that also asks vanilla for those that come later.
                isThere &= chunk.terrain() != null;
            }
            return isThere;
        });
        this.forEachChunk(checks, "terrain: biomes, caves and fluids are vanilla's", index -> {
            ChunkAccess terrain = this.chunks.get(index).terrain();
            check(terrain != null, "a chunk is gone in spite of its ticket");
            this.reference.checkBiomes(terrain);
            this.reference.checkTerrain(terrain);
            check(countRedstone(blocks(terrain)) == 0, "there are features in the terrain's step");
        });
        checks.await("terrain: turns have generated it", SETTLE_LIMIT, () ->
                this.haveFinished(PAIRS * CHUNKS_AROUND_PAIR, CHUNKS));
    }

    /** What vanilla does with the noise of turns: features, light and a chunk that the level can use. */
    private void scheduleFull(TickedChecks checks) {
        checks.then("terrain: ask for full chunks", () -> this.chunks.forEach(RemoteChunk::askForFull));
        checks.await("terrain: the full chunks are there", GENERATION_LIMIT, this::areFull);
        checks.await("terrain: turns have generated what they needed", SETTLE_LIMIT, () ->
                // The features of a chunk need the terrain of all its neighbours.
                this.haveFinished(PAIRS * CHUNKS_AROUND_PAIR, PAIRS * CHUNKS_AROUND_PAIR));
        checks.await("terrain: the sky lights the surface and not the bottom", SETTLE_LIMIT, this::hasSkyLight);
        this.forEachChunk(checks, "terrain: remember the blocks", index ->
                this.generated.add(blocks(this.chunks.get(index).requireFull())));
        checks.then("terrain: there are features", this::checkFeatures);
    }

    /** What was changed comes back from the disk, and the rest of the chunk with it. */
    private void scheduleReload(TickedChecks checks) {
        checks.then("terrain: change blocks on both sides of the borders", this::placeEdits);
        checks.await("terrain: the lamps shine across the borders", SETTLE_LIMIT, this::doLampsShine);
        this.forEachChunk(checks, "terrain: remember the changed blocks", index ->
                this.edited.add(blocks(this.chunks.get(index).requireFull())));

        checks.then("terrain: remove the tickets", this::removeTickets);
        checks.await("terrain: the chunks are unloaded", STORAGE_LIMIT, this::areUnloaded);
        checks.then("terrain: ask the storage to write", () ->
                this.written = this.level.getChunkSource().chunkMap.synchronize(true));
        checks.await("terrain: the chunks are written", STORAGE_LIMIT, this::isWritten);

        checks.then("terrain: ask for the chunks again", () -> this.chunks.forEach(RemoteChunk::askForFull));
        checks.await("terrain: the chunks are back", GENERATION_LIMIT, this::areFull);
        this.forEachChunk(checks, "terrain: every block was saved", index -> {
            LevelChunk chunk = this.chunks.get(index).requireFull();
            this.reference.checkBiomes(chunk);
            checkSame(chunk, this.edited.get(index));
        });
        checks.await("terrain: the light is back", SETTLE_LIMIT, () -> this.hasSkyLight() && this.doLampsShine());
    }

    /** One chunk per tick, so that no tick takes long. */
    private void forEachChunk(TickedChecks checks, String label, IntConsumer action) {
        for (int i = 0; i < CHUNKS; i++) {
            int index = i;
            checks.then(label + ", chunk " + (i + 1) + " of " + CHUNKS, () -> action.accept(index));
        }
    }

    /** Looks at one place per call: first in the south, then in the north. */
    private boolean findPlaces() {
        check(this.triedPlaces < MAX_PLACES, "no place is suitable to compare the noise at");
        int distance = FIRST_PLACE + this.triedPlaces * PLACE_SPACING;
        int z = this.chunks.isEmpty() ? distance : -distance;
        this.triedPlaces++;

        ChunkPos west = new ChunkPos(-1, z);
        ChunkPos east = new ChunkPos(0, z);
        if (!this.reference.isSuitable(west) || !this.reference.isSuitable(east)) {
            return false;
        }

        this.chunks.add(new RemoteChunk(this.level, west));
        this.chunks.add(new RemoteChunk(this.level, east));
        this.triedPlaces = 0;
        return this.chunks.size() == CHUNKS;
    }

    private void askForTerrain() {
        this.biomesBefore = this.vanadium.generation().progress(Step.BIOMES);
        this.terrainBefore = this.vanadium.generation().progress(Step.TERRAIN);
        this.chunks.forEach(RemoteChunk::askForTerrain);
    }

    /**
     * Whether turns have run that many jobs since {@link #askForTerrain}. Other chunks may be generated meanwhile, so
     * these are minimums. A chunk is there shortly before its last job counts as finished.
     */
    private boolean haveFinished(int biomes, int terrain) {
        this.checkNoneHandedOver();
        return this.vanadium.generation().progress(Step.BIOMES).finished() - this.biomesBefore.finished() >= biomes
                && this.vanadium.generation().progress(Step.TERRAIN).finished() - this.terrainBefore.finished()
                >= terrain;
    }

    private void checkNoneHandedOver() {
        check(this.vanadium.generation().progress(Step.BIOMES).handedOver() == 0
                && this.vanadium.generation().progress(Step.TERRAIN).handedOver() == 0,
                "Minecraft's threads got a job");
    }

    private boolean areFull() {
        boolean areFull = true;
        for (RemoteChunk chunk : this.chunks) {
            areFull &= chunk.full() != null;
        }
        return areFull;
    }

    private boolean areUnloaded() {
        return this.chunks.stream().allMatch(RemoteChunk::isUnloaded);
    }

    /** Throws what the storage has thrown. */
    private boolean isWritten() {
        CompletableFuture<Void> writing = Objects.requireNonNull(this.written, "nobody asked the storage to write");
        if (!writing.isDone()) {
            return false;
        }
        writing.join();
        return true;
    }

    /** In every column. */
    private boolean hasSkyLight() {
        for (RemoteChunk remote : this.chunks) {
            LevelChunk chunk = remote.requireFull();
            check(chunk.isLightCorrect(), () -> remote + " has no light");
            ChunkPos pos = remote.pos();
            for (BlockPos bottom : BlockPos.betweenClosed(pos.getMinBlockX(), chunk.getMinY(), pos.getMinBlockZ(),
                    pos.getMaxBlockX(), chunk.getMinY(), pos.getMaxBlockZ())) {
                BlockPos open = bottom.atY(firstOpenY(chunk, bottom));
                if (this.level.getBrightness(LightLayer.SKY, open) != FULL_LIGHT
                        || this.level.getBrightness(LightLayer.SKY, bottom) != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Above everything in the column of the block. */
    private static int firstOpenY(LevelChunk chunk, BlockPos block) {
        return chunk.getHeight(Heightmap.Types.WORLD_SURFACE, block.getX(), block.getZ()) + 1;
    }

    /** Only features place redstone ore, and they do so below every biome. */
    private void checkFeatures() {
        for (int west = 0; west < CHUNKS; west += 2) {
            int redstone = countRedstone(this.generated.get(west)) + countRedstone(this.generated.get(west + 1));
            RemoteChunk chunk = this.chunks.get(west);
            check(redstone > 0, () -> "there are no ores in " + chunk + " and the one to its east");
        }
    }

    private static int countRedstone(BlockState[] blocks) {
        int count = 0;
        for (BlockState block : blocks) {
            if (block.is(Blocks.REDSTONE_ORE) || block.is(Blocks.DEEPSLATE_REDSTONE_ORE)) {
                count++;
            }
        }
        return count;
    }

    /** For each pair a lamp on the surface, and deep below it a block on each side that the Overworld never has. */
    private void placeEdits() {
        for (int i = 0; i < CHUNKS; i += 2) {
            LevelChunk west = this.chunks.get(i).requireFull();
            LevelChunk east = this.chunks.get(i + 1).requireFull();
            int z = west.getPos().getMinBlockZ();
            BlockPos westMarker = new BlockPos(west.getPos().getMaxBlockX(), west.getMinY() + MARKER_HEIGHT, z);
            BlockPos eastMarker = westMarker.east();
            this.place(westMarker, Blocks.PURPUR_BLOCK.defaultBlockState());
            this.place(eastMarker, Blocks.END_STONE_BRICKS.defaultBlockState());

            BlockPos lamp = westMarker.atY(Math.max(firstOpenY(west, westMarker), firstOpenY(east, eastMarker)));
            this.place(lamp, Blocks.SEA_LANTERN.defaultBlockState());
            this.lamps.add(lamp);
        }
    }

    private void place(BlockPos pos, BlockState state) {
        BlockState before = this.level.getBlockState(pos);
        check(!before.is(state.getBlock()), () -> "there is " + state + " at " + pos + " already");
        check(this.level.setBlock(pos, state, PLACE_FLAGS), () -> "no block could be placed at " + pos);
        this.edits.add(new Edit(pos, before, state));
    }

    /** The block to the east of a lamp is in the other chunk. */
    private boolean doLampsShine() {
        for (BlockPos lamp : this.lamps) {
            if (this.level.getBrightness(LightLayer.BLOCK, lamp) != FULL_LIGHT
                    || this.level.getBrightness(LightLayer.BLOCK, lamp.east()) != FULL_LIGHT - 1) {
                return false;
            }
        }
        return true;
    }

    private void undoEdits() {
        for (Edit edit : this.edits) {
            check(this.level.getBlockState(edit.pos) == edit.placed, () -> "a changed block is gone: " + edit);
            check(this.level.setBlock(edit.pos, edit.before, PLACE_FLAGS), () -> "could not be undone: " + edit);
        }
        for (int i = 0; i < CHUNKS; i++) {
            checkSame(this.chunks.get(i).requireFull(), this.generated.get(i));
        }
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

    /** At the end of the run: nothing of this is left in the running server. */
    void checkSettled() {
        this.checkNoneHandedOver();
        for (RemoteChunk chunk : this.chunks) {
            check(!chunk.isPresent(), () -> chunk + " was loaded again");
        }
    }
}
