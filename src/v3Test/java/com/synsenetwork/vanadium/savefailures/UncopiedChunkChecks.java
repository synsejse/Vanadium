package com.synsenetwork.vanadium.savefailures;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.SaveListener;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.save.ChunkSavesAccess;
import com.synsenetwork.vanadium.save.LevelEntitiesAccess;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.ValueOutput;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Chunks and entities that can't be saved. Each flushed save fails for them, not only the first. A chunk that can't be
 * copied stays in memory when nobody needs it any more, while others leave, and who comes back gets it with its
 * changes. Once it can be copied, a flushed save has it and it leaves. The same goes for a chunk whose copy can't be
 * encoded, also if that is known only after nobody needs the chunk any more or while somebody comes back. No other
 * thread waits for an encoder meanwhile. Entities whose file can't be read end a flushed save instead of holding it.
 * Neither keeps a server from stopping.
 */
final class UncopiedChunkChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Far from what the other checks build. */
    private static final ChunkPos PLACE = new ChunkPos(-150, 300);
    private static final ChunkPos OTHER = new ChunkPos(-150, 330);

    /** The only one in its region whose entities have a file. */
    private static final ChunkPos UNREADABLE = new ChunkPos(900, 900);

    private static final String CHUNKS = "the chunks of minecraft:overworld";
    private static final String ENTITIES = "the entities of minecraft:overworld";

    private static final int SECTOR_BYTES = 4096;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Can't be copied for the disk while it fails, and so neither can its chunk. Server thread. */
    private static final class UnsavableBarrel extends BarrelBlockEntity {
        private final MinecraftServer server;
        private final LevelChunk chunk;
        private boolean isFailing = true;
        private boolean isStopping;

        /** Failed ones. */
        private int attempts;

        private UnsavableBarrel(MinecraftServer server, LevelChunk chunk, BlockPos pos, BlockState state) {
            super(pos, state);
            this.server = server;
            this.chunk = chunk;
        }

        @Override
        protected void saveAdditional(ValueOutput output) {
            // The server takes this for a save of its own only once the last flushed save has ended.
            if (this.isFailing || this.isStopping && this.server.isCurrentlySaving()) {
                this.attempts++;
                throw new IllegalStateException("the checks fail this copy");
            }
            super.saveAdditional(output);
            if (this.isStopping) {
                // Else there would be nothing left to copy for the server that stops.
                this.chunk.markUnsaved();
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ChunkMap chunks;
    private final ChunkSavesAccess saves;
    private final AtomicInteger activeWrites;
    private final BlockPos marker;
    private final BlockPos barrelPos;

    private SaveListener listener = new SaveListener();
    private @Nullable LevelChunk chunk;
    private @Nullable UnsavableBarrel barrel;
    private @Nullable Holder<Biome> biome;
    private @Nullable HeldBiome heldBiome;
    private @Nullable Entity stand;
    private @Nullable CompletableFuture<Optional<CompoundTag>> reading;
    private int attemptsBefore;
    private boolean finished;

    UncopiedChunkChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.chunks = this.level.getChunkSource().chunkMap;
        this.saves = (ChunkSavesAccess) this.chunks;
        this.activeWrites = Reflection.get(Reflection.field(ChunkMap.class, "activeChunkWrites"), this.chunks);
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.marker = PLACE.getBlockAt(2, groundY, 2);
        this.barrelPos = PLACE.getBlockAt(4, groundY, 2);

        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.beginStop());
        ServerLevelEvents.UNLOAD.register((_, unloaded) -> this.checkUnloaded(unloaded));
    }

    void schedule(TickedChecks checks) {
        this.scheduleUncopied(checks);
        this.scheduleUnencoded(checks);
        this.scheduleLeaving(checks);
        this.scheduleUnreadable(checks);
        checks.then("uncopied: prepare a chunk for the stop", () -> {
            this.placeBarrel();
            this.barrel().isFailing = false;
            this.finished = true;
        });
    }

    private void scheduleUncopied(TickedChecks checks) {
        checks.then("uncopied: load two chunks", () -> {
            this.force(PLACE, true);
            this.force(OTHER, true);
        });
        checks.await("uncopied: they tick", LIMIT, () -> this.isTicking(PLACE) && this.isTicking(OTHER));
        checks.then("uncopied: change a chunk that can't be copied", () -> {
            this.place(this.marker, Blocks.GOLD_BLOCK);
            this.placeBarrel();
            this.flush();
        });
        checks.await("uncopied: the save fails", LIMIT, () -> this.listener.hasFailed(CHUNKS));
        // Nothing has changed the chunk since, so it has to be unsaved still.
        checks.then("uncopied: save again", this::flush);
        checks.await("uncopied: the next save fails, too", LIMIT, () -> this.listener.hasFailed(CHUNKS));
        checks.await("uncopied: the failed copies are not counted as writes", LIMIT,
                () -> this.activeWrites.get() == 0);

        checks.then("uncopied: let both chunks go", this::letGo);
        checks.await("uncopied: it is tried and stays, and the other one leaves", LIMIT,
                () -> this.isKept() && !this.isInMemory(OTHER));
        checks.then("uncopied: come back", () -> this.force(PLACE, true));
        checks.await("uncopied: the chunk ticks again", LIMIT, () -> this.isTicking(PLACE));
        checks.then("uncopied: it is the same one", () -> {
            check(this.loaded() == this.chunk, "another chunk was loaded in place of the one that was kept");
            check(this.level.getBlockEntity(this.barrelPos) == this.barrel, "the barrel was replaced");
            check(this.level.getBlockState(this.marker).is(Blocks.GOLD_BLOCK), "the chunk has lost its change");
            this.flush();
        });
        checks.await("uncopied: a save fails for the chunk that came back", LIMIT,
                () -> this.listener.hasFailed(CHUNKS));

        checks.then("uncopied: let it go once more", this::letGo);
        checks.await("uncopied: it is kept again", LIMIT, this::isKept);
        checks.then("uncopied: save when it can be copied", () -> {
            this.barrel().isFailing = false;
            this.flush();
        });
        checks.await("uncopied: the save succeeds", LIMIT, () -> this.listener.hasSucceeded());
        checks.await("uncopied: the chunk leaves", LIMIT, () -> !this.isInMemory(PLACE));
        this.scheduleRead(checks, "uncopied: the file has the change", "minecraft:gold_block");
    }

    /** The copy works here, and what fails is another thread that makes the file's data of it. */
    private void scheduleUnencoded(TickedChecks checks) {
        checks.then("unencoded: load the chunk", () -> this.force(PLACE, true));
        checks.await("unencoded: it ticks", LIMIT, () -> this.isTicking(PLACE));
        checks.then("unencoded: save a biome that isn't registered", () -> {
            this.place(this.marker, Blocks.DIAMOND_BLOCK);
            PalettedContainer<Holder<Biome>> biomes = this.biomes();
            this.biome = biomes.get(0, 0, 0);
            biomes.set(0, 0, 0, Holder.direct(this.biome.value()));
            this.flush();
        });
        checks.await("unencoded: the save fails", LIMIT, () -> this.listener.hasFailed(CHUNKS));
        checks.then("unencoded: save again", this::flush);
        checks.await("unencoded: the next save fails, too", LIMIT, () -> this.listener.hasFailed(CHUNKS));
        checks.then("unencoded: save with the biome of before", () -> {
            this.biomes().set(0, 0, 0, Objects.requireNonNull(this.biome));
            this.flush();
        });
        checks.await("unencoded: the save succeeds", LIMIT, () -> this.listener.hasSucceeded());
        this.scheduleRead(checks, "unencoded: the file has the change", "minecraft:diamond_block");
    }

    /** The copy works, and the chunk looks saved. Whether it is depends on an encoder that the checks hold. */
    private void scheduleLeaving(TickedChecks checks) {
        checks.then("leaving: load two chunks", () -> {
            this.force(PLACE, true);
            this.force(OTHER, true);
        });
        checks.await("leaving: they tick", LIMIT, () -> this.isTicking(PLACE) && this.isTicking(OTHER));
        checks.then("leaving: the type of each chunk's file is known", this::checkTypesKnown);
        checks.then("leaving: change a chunk, hold its encoder and let both go", () -> {
            this.place(this.marker, Blocks.EMERALD_BLOCK);
            this.chunk = this.loaded();
            this.holdEncoder();
            this.force(PLACE, false);
            this.force(OTHER, false);
        });
        checks.await("leaving: the chunk waits for its encoder, and the other one leaves", LIMIT, () ->
                this.held().attempts() > 0 && contains(this.saves.vanadium$unloadingChunks(), PLACE)
                        && !this.isInMemory(OTHER));

        checks.then("leaving: come back before the encoder ends", () -> this.force(PLACE, true));
        checks.await("leaving: the chunk ticks again", LIMIT, () -> this.isTicking(PLACE));
        checks.then("leaving: fail the encoder", () -> {
            check(this.loaded() == this.chunk, "another chunk was loaded in place of the one that waited");
            checkNobodyWaitsForEncoder();
            this.held().fail();
        });
        checks.await("leaving: the chunk that came back is unsaved again", LIMIT, () -> this.loaded().isUnsaved());

        checks.then("leaving: change it once more and let it go", () -> {
            this.place(this.marker, Blocks.NETHERITE_BLOCK);
            this.attemptsBefore = this.held().attempts();
            this.force(PLACE, false);
        });
        // Unsaved after an attempt, so the host knows of the failure. Nobody has asked for a save.
        checks.await("leaving: the encoder fails, and the chunk stays", LIMIT, () ->
                this.held().attempts() > this.attemptsBefore && Objects.requireNonNull(this.chunk).isUnsaved()
                        && contains(this.saves.vanadium$unloadingChunks(), PLACE));
        checks.then("leaving: save", this::flush);
        checks.await("leaving: the save fails", LIMIT, () -> this.listener.hasFailed(CHUNKS));
        checks.then("leaving: save when it can be encoded", () -> {
            this.held().succeed();
            this.flush();
        });
        checks.await("leaving: the save succeeds", LIMIT, () -> this.listener.hasSucceeded());
        checks.await("leaving: the chunk leaves", LIMIT, () -> !this.isInMemory(PLACE));
        this.scheduleRead(checks, "leaving: the file has the change", "minecraft:netherite_block");

        checks.then("leaving: load it again", () -> this.force(PLACE, true));
        checks.await("leaving: its replacement ticks", LIMIT, () -> this.isTicking(PLACE));
        checks.then("leaving: the replacement has the change", () -> {
            check(this.loaded() != this.chunk, "the chunk that had left is back");
            check(this.level.getBlockState(this.marker).is(Blocks.NETHERITE_BLOCK),
                    "the replacement was loaded without the change");
        });
    }

    /** To save an unfinished chunk whose type is unknown, the server thread would have to wait for its file. */
    private void checkTypesKnown() {
        Long2ByteMap types = Reflection.get(Reflection.field(ChunkMap.class, "chunkTypeCache"), this.chunks);
        int unfinished = 0;
        for (ChunkHolder holder : this.saves.vanadium$visibleChunks()) {
            ChunkAccess loaded = holder.getLatestChunk();
            if (loaded == null) {
                continue;
            }
            check(types.containsKey(holder.getPos().pack()), () -> "nobody knows the type of " + holder.getPos());
            if (loaded.getPersistedStatus().getChunkType() == ChunkType.PROTOCHUNK) {
                unfinished++;
            }
        }
        check(unfinished > 0, "no unfinished chunk was in memory");
    }

    /** While one is held. It has been for long enough that a thread which waits for it would be there. */
    private static void checkNobodyWaitsForEncoder() {
        for (Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
            boolean isWaiting = false;
            boolean isSaving = false;
            for (StackTraceElement frame : thread.getValue()) {
                isWaiting |= frame.getClassName().equals(CompletableFuture.class.getName())
                        && frame.getMethodName().equals("waitingGet");
                isSaving |= frame.getClassName().equals(ChunkMap.class.getName());
            }
            check(!isWaiting || !isSaving, () -> thread.getKey().getName() + " waits for an encoder");
        }
    }

    private void scheduleUnreadable(TickedChecks checks) {
        checks.then("unreadable: load a chunk with a damaged file of entities", () -> {
            this.writeDamagedEntities();
            this.force(UNREADABLE, true);
        });
        checks.await("unreadable: the chunk is there, and its entities can't be read", LIMIT, () ->
                this.level.getChunkSource().getChunkNow(UNREADABLE.x(), UNREADABLE.z()) != null
                        && ((LevelEntitiesAccess) this.level).vanadium$entitySaves()
                                .vanadium$isUnreadable(UNREADABLE.pack()));
        checks.then("unreadable: save with another entity in it", () -> {
            this.addStand();
            this.flush();
        });
        checks.await("unreadable: the save ends and fails", LIMIT, () -> this.listener.hasFailed(ENTITIES));
        checks.then("unreadable: save without the entity", () -> {
            Objects.requireNonNull(this.stand).discard();
            this.flush();
        });
        checks.await("unreadable: the save succeeds", LIMIT, () -> this.listener.hasSucceeded());
    }

    /** Reads through the level's storage. After a flushed save nothing waits to be written, so this is the file. */
    private void scheduleRead(TickedChecks checks, String label, String block) {
        checks.then(label + ": read it", () -> this.reading = this.chunks.read(PLACE));
        checks.await(label, LIMIT, () -> {
            CompletableFuture<Optional<CompoundTag>> read = Objects.requireNonNull(this.reading);
            if (!read.isDone()) {
                return false;
            }
            check(read.join().orElseThrow().toString().contains(block), () -> block + " is not in the file");
            return true;
        });
    }

    private void flush() {
        this.listener = SaveListener.run(this.server, SaveListener.FLUSH);
    }

    private void force(ChunkPos pos, boolean forced) {
        this.level.setChunkForced(pos.x(), pos.z(), forced);
    }

    private void letGo() {
        this.attemptsBefore = this.barrel().attempts;
        this.force(PLACE, false);
        this.force(OTHER, false);
    }

    /** Out of the world, still in memory and not for want of an attempt. */
    private boolean isKept() {
        return contains(this.saves.vanadium$unloadingChunks(), PLACE)
                && this.barrel().attempts > this.attemptsBefore;
    }

    private boolean isInMemory(ChunkPos pos) {
        return contains(this.saves.vanadium$visibleChunks(), pos)
                || contains(this.saves.vanadium$unloadingChunks(), pos);
    }

    private static boolean contains(Collection<ChunkHolder> holders, ChunkPos pos) {
        for (ChunkHolder holder : holders) {
            if (holder.getPos().equals(pos)) {
                return true;
            }
        }
        return false;
    }

    private boolean isTicking(ChunkPos pos) {
        return this.level.isPositionTickingWithEntitiesLoaded(pos.pack());
    }

    private LevelChunk loaded() {
        return Objects.requireNonNull(this.level.getChunkSource().getChunkNow(PLACE.x(), PLACE.z()),
                "the chunk is not loaded");
    }

    private UnsavableBarrel barrel() {
        return Objects.requireNonNull(this.barrel);
    }

    private void place(BlockPos pos, Block block) {
        check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), () -> "nothing was placed at " + pos);
    }

    /** In place of Minecraft's own, which the block brings along. */
    private void placeBarrel() {
        // One may be there from before.
        this.level.setBlockAndUpdate(this.barrelPos, Blocks.BARREL.defaultBlockState());
        this.chunk = this.loaded();
        this.barrel = new UnsavableBarrel(this.server, this.chunk, this.barrelPos,
                this.level.getBlockState(this.barrelPos));
        this.level.setBlockEntity(this.barrel);
        this.chunk.markUnsaved();
    }

    private PalettedContainer<Holder<Biome>> biomes() {
        return (PalettedContainer<Holder<Biome>>) this.loaded().getSection(0).getBiomes();
    }

    private HeldBiome held() {
        return Objects.requireNonNull(this.heldBiome);
    }

    private void holdEncoder() {
        PalettedContainer<Holder<Biome>> biomes = this.biomes();
        this.heldBiome = new HeldBiome(this.level.registryAccess().lookupOrThrow(Registries.BIOME),
                (Holder.Reference<Biome>) biomes.get(0, 0, 0));
        biomes.set(0, 0, 0, this.heldBiome);
        this.loaded().markUnsaved();
    }

    private void addStand() {
        Entity created = Objects.requireNonNull(EntityTypes.ARMOR_STAND.create(this.level, EntitySpawnReason.COMMAND));
        BlockPos pos = UNREADABLE.getBlockAt(8, this.marker.getY(), 8);
        created.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
        check(this.level.addFreshEntity(created), "the armor stand was not added");
        this.stand = created;
    }

    /** A region file in which the chunk's sector says that it is compressed, and isn't. */
    private void writeDamagedEntities() {
        Path file = DimensionType.getStorageFolder(this.level.dimension(),
                this.server.getWorldPath(LevelResource.ROOT)).resolve("entities")
                .resolve("r." + UNREADABLE.getRegionX() + "." + UNREADABLE.getRegionZ() + ".mca");
        int index = UNREADABLE.getRegionLocalX() + UNREADABLE.getRegionLocalZ() * ChunkPos.REGION_SIZE;

        // Two sectors of header, and the chunk in the third one: its length, 1 for GZIP, and zeros.
        ByteBuffer content = ByteBuffer.allocate(3 * SECTOR_BYTES);
        content.putInt(index * Integer.BYTES, 2 << 8 | 1);
        content.putInt(2 * SECTOR_BYTES, 16);
        content.put(2 * SECTOR_BYTES + Integer.BYTES, (byte) 1);
        try {
            check(!Files.exists(file), () -> file + " is there already");
            Files.createDirectories(file.getParent());
            Files.write(file, content.array());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** From here on the flushed saves that are still running can copy the chunk, and the server's own can't. */
    private void beginStop() {
        if (this.barrel != null) {
            this.barrel.isFailing = false;
        }
        if (this.heldBiome != null) {
            this.heldBiome.succeed();
        }
        if (this.finished) {
            this.barrel().isStopping = true;
            this.attemptsBefore = this.barrel().attempts;
            this.loaded().markUnsaved();
        }
        // Also after a failure, so that the world doesn't keep them loaded.
        this.force(PLACE, false);
        this.force(OTHER, false);
        this.force(UNREADABLE, false);
    }

    /** All chunks have left, and the entities are saved next. The server would not end if either waited for ever. */
    private void checkUnloaded(ServerLevel unloaded) {
        if (unloaded != this.level || !this.finished) {
            return;
        }
        check(this.barrel().attempts > this.attemptsBefore, "the stopping server did not try to copy the chunk");
        check(!this.isInMemory(PLACE), "the chunk is still in memory");
        this.addStand();
    }
}
