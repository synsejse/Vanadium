package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.TagType;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.nbt.visitors.SkipAll;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Four chunks around the corner of four region files are changed, unloaded, flushed and loaded again. A held operation
 * on one of the files doesn't keep the server from the other three, and Minecraft alone finds the changes in them.
 */
final class StorageChecks {
    /** In chunks. Divisible by 32, and far from the spawn and from what {@link OverworldChecks} looks at. */
    private static final int CORNER_X = 40 * ChunkPos.REGION_SIZE;
    private static final int CORNER_Z = -40 * ChunkPos.REGION_SIZE;

    /** In blocks above the bottom of the world. */
    private static final int FLUSHED_HEIGHT = 20;
    private static final int UNFLUSHED_HEIGHT = 24;

    /** What the Overworld never has. */
    private static final BlockState FLUSHED = Blocks.PURPUR_BLOCK.defaultBlockState();
    private static final BlockState UNFLUSHED = Blocks.END_STONE_BRICKS.defaultBlockState();

    /** Without effects on the blocks around it. */
    private static final int PLACE_FLAGS = Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;

    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration STORAGE_LIMIT = Duration.ofSeconds(60);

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

    private final ServerLevel level;
    private final Path regionFolder;
    private final RegionStorageInfo info;
    private final List<RemoteChunk> chunks = new ArrayList<>();
    private final HeldScan hold = new HeldScan();

    /** What the next step waits for. */
    private @Nullable CompletableFuture<Void> running;

    /** From {@link #holdFirstFile} on, for the first file. */
    private @Nullable CompletableFuture<Void> held;
    private @Nullable CompletableFuture<Void> behindHeld;

    StorageChecks(ServerLevel level) {
        this.level = level;
        this.regionFolder = DimensionType.getStorageFolder(level.dimension(),
                level.getServer().getWorldPath(LevelResource.ROOT)).resolve("region");
        this.info = level.getChunkSource().chunkMap.storageInfo();
        for (int z = CORNER_Z - 1; z <= CORNER_Z; z++) {
            for (int x = CORNER_X - 1; x <= CORNER_X; x++) {
                this.chunks.add(new RemoteChunk(level, new ChunkPos(x, z)));
            }
        }
        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.chunks.forEach(remote -> remote.noteUnload(chunk)));
    }

    /** Lets go of the chunks and of the held file, also after a failure. */
    void release() {
        this.hold.released.countDown();
        this.chunks.forEach(RemoteChunk::removeTickets);
    }

    void schedule(TickedChecks checks) {
        this.scheduleLoad(checks, "for the first time");
        checks.then("storage: change a block in each file", () -> this.place(FLUSHED_HEIGHT, FLUSHED));
        this.scheduleUnload(checks);
        checks.then("storage: flush", () -> this.running = this.level.getChunkSource().chunkMap.synchronize(true));
        this.awaitRunning(checks, "storage: the files are flushed");
        checks.then("storage: let Minecraft alone read copies of the files", () ->
                this.running = CompletableFuture.runAsync(this::checkCopies,
                        command -> Thread.ofPlatform().daemon().name("storage checks").start(command)));
        this.awaitRunning(checks, "storage: Minecraft finds the changes");

        this.scheduleIndependence(checks);

        this.scheduleLoad(checks, "from the disk");
        checks.then("storage: the flushed changes are there", () -> this.checkPlaced(FLUSHED_HEIGHT, FLUSHED));

        // Nobody waits for these writes, so the chunks may come back from memory.
        checks.then("storage: change another block", () -> this.place(UNFLUSHED_HEIGHT, UNFLUSHED));
        this.scheduleUnload(checks);
        this.scheduleLoad(checks, "right after the unload");
        checks.then("storage: all changes are there", () -> {
            this.checkPlaced(FLUSHED_HEIGHT, FLUSHED);
            this.checkPlaced(UNFLUSHED_HEIGHT, UNFLUSHED);
        });
        this.scheduleUnload(checks);
    }

    private void scheduleLoad(TickedChecks checks, String when) {
        checks.then("storage: ask for the chunks " + when, () -> this.chunks.forEach(RemoteChunk::askForFull));
        checks.await("storage: the chunks are there " + when, GENERATION_LIMIT, () -> {
            boolean areFull = true;
            for (RemoteChunk chunk : this.chunks) {
                areFull &= chunk.full() != null;
            }
            return areFull;
        });
    }

    private void scheduleUnload(TickedChecks checks) {
        checks.then("storage: remove the tickets", () -> this.chunks.forEach(RemoteChunk::removeTickets));
        checks.await("storage: the chunks are unloaded", STORAGE_LIMIT, () ->
                this.chunks.stream().allMatch(RemoteChunk::isUnloaded));
    }

    /** One file is in the middle of an operation, and the other three answer. */
    private void scheduleIndependence(TickedChecks checks) {
        checks.then("storage: hold the first file", this::holdFirstFile);
        checks.await("storage: the first file is held", STORAGE_LIMIT, () -> this.hold.entered.getCount() == 0);
        checks.then("storage: read the other files", this::scanOtherFiles);
        this.awaitRunning(checks, "storage: the other files have answered");
        checks.then("storage: the held file has not answered", () -> {
            check(!Objects.requireNonNull(this.held).isDone(), "the first file was not held");
            check(!Objects.requireNonNull(this.behindHeld).isDone(), "one file was used twice at a time");
            this.hold.released.countDown();
            this.running = CompletableFuture.allOf(this.held, this.behindHeld);
        });
        this.awaitRunning(checks, "storage: the held file goes on");
    }

    private void awaitRunning(TickedChecks checks, String label) {
        checks.await(label, STORAGE_LIMIT, () -> {
            CompletableFuture<Void> current = Objects.requireNonNull(this.running, "nothing was started");
            if (!current.isDone()) {
                return false;
            }
            current.join();
            return true;
        });
    }

    private void holdFirstFile() {
        ChunkPos first = this.chunks.getFirst().pos();
        this.held = this.level.getChunkSource().chunkScanner().scanChunk(first, this.hold);
        this.behindHeld = this.level.getChunkSource().chunkScanner().scanChunk(first, SkipAll.INSTANCE);
    }

    private void scanOtherFiles() {
        List<CompletableFuture<Void>> scans = new ArrayList<>();
        for (RemoteChunk chunk : this.chunks.subList(1, this.chunks.size())) {
            CollectFields fields = new CollectFields(new FieldSelector(IntTag.TYPE, "DataVersion"));
            scans.add(this.level.getChunkSource().chunkScanner().scanChunk(chunk.pos(), fields).thenRun(() ->
                    check(fields.getResult() instanceof CompoundTag tag && tag.contains("DataVersion"),
                            () -> chunk + " is not in its file")));
        }
        this.running = CompletableFuture.allOf(scans.toArray(CompletableFuture<?>[]::new));
    }

    private BlockPos marker(RemoteChunk chunk, int height) {
        return chunk.pos().getWorldPosition().atY(this.level.getMinY() + height);
    }

    private void place(int height, BlockState state) {
        for (RemoteChunk chunk : this.chunks) {
            BlockPos pos = this.marker(chunk, height);
            check(this.level.setBlock(pos, state, PLACE_FLAGS), () -> "no block could be placed at " + pos);
        }
    }

    private void checkPlaced(int height, BlockState state) {
        for (RemoteChunk chunk : this.chunks) {
            BlockPos pos = this.marker(chunk, height);
            BlockState actual = chunk.requireFull().getBlockState(pos);
            check(actual == state, () -> "there is " + actual + " at " + pos + ", where " + state + " was");
        }
    }

    /** Copies, because Minecraft's reader also pads a file when it closes it, and the server has these open. */
    private void checkCopies() {
        try {
            Path copies = Files.createTempDirectory("vanadium-storage");
            try {
                for (RemoteChunk chunk : this.chunks) {
                    String name = "r." + chunk.pos().getRegionX() + "." + chunk.pos().getRegionZ() + ".mca";
                    Files.copy(this.regionFolder.resolve(name), copies.resolve(name));
                }
                this.checkWithMinecraft(copies);
            } finally {
                for (RemoteChunk chunk : this.chunks) {
                    Files.deleteIfExists(copies.resolve(
                            "r." + chunk.pos().getRegionX() + "." + chunk.pos().getRegionZ() + ".mca"));
                }
                Files.delete(copies);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void checkWithMinecraft(Path folder) throws IOException {
        try (RegionFileStorage storage = new RegionFileStorage(this.info, folder, false)) {
            for (RemoteChunk chunk : this.chunks) {
                CompoundTag data = storage.read(chunk.pos());
                check(data != null, () -> chunk + " is not in its file");
                check(data.toString().contains("minecraft:purpur_block"),
                        () -> chunk + " was written without its change");
            }
        }
    }
}
