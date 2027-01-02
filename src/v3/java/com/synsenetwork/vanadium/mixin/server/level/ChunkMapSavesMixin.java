package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.save.ChunkSavesAccess;
import com.synsenetwork.vanadium.save.KeptChunks;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Lets a flushed save go through the chunks, and keeps the changes of one that can't be copied. Vanilla marks a chunk
 * as saved before it copies it and unloads it whatever comes of that, so a later save would find nothing to do and
 * report success. Here a chunk stays in memory until its copy is encoded, and is unsaved again if that or the copy
 * fails. Whoever needs it again gets it from there. With too many of them the server stops, and only then lets go of
 * one that still fails.
 *
 * <p>Vanilla also keeps a background thread waiting while another one encodes the chunk. Here the storage gets the
 * encoder itself.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapSavesMixin implements ChunkSavesAccess {
    @Shadow
    @Final
    private static Logger LOGGER;

    @Shadow
    private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;

    @Shadow
    @Final
    private Long2ObjectLinkedOpenHashMap<ChunkHolder> updatingChunkMap;

    @Shadow
    @Final
    private Long2ObjectLinkedOpenHashMap<ChunkHolder> pendingUnloads;

    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    @Final
    private PoiManager poiManager;

    /**
     * By packed position, what the file has or is about to get: 1 for a full chunk, -1 for anything that an unfinished
     * one may replace, and 0 if nobody has looked. Never forgets a position.
     */
    @Shadow
    @Final
    private Long2ByteMap chunkTypeCache;

    /** By packed position, when vanilla may save a chunk again between two autosaves. */
    @Shadow
    @Final
    private Long2LongMap nextChunkSaveTime;

    /** Packed positions. */
    @Shadow
    @Final
    private LongSet chunksToEagerlySave;

    @Shadow
    @Final
    private AtomicInteger activeChunkWrites;

    @Unique
    private KeptChunks vanadium$kept;

    @Shadow
    private byte markPosition(ChunkPos pos, ChunkType type) {
        throw new AssertionError();
    }

    @Shadow
    private void processUnloads(BooleanSupplier haveTime) {
        throw new AssertionError();
    }

    @Shadow
    private void scheduleUnload(long pos, ChunkHolder chunkHolder) {
        throw new AssertionError();
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createKept(CallbackInfo ci) {
        this.vanadium$kept = new KeptChunks();
    }

    /**
     * @author Vanadium
     * @reason vanilla forgets the changes of a chunk that can't be copied, and has one thread wait for the encoder of
     *         another
     */
    @Overwrite
    private boolean save(ChunkAccess chunk) {
        try {
            this.poiManager.flush(chunk.getPos());
            return chunk.tryMarkSaved() && this.vanadium$copy(chunk);
        } catch (Throwable t) {
            this.vanadium$keepUnsaved(chunk);
            throw t;
        }
    }

    /** Returns false for a chunk that vanilla doesn't save, and for one that can't be copied and is unsaved again. */
    @Unique
    private boolean vanadium$copy(ChunkAccess chunk) {
        ChunkPos pos = chunk.getPos();
        try {
            ChunkStatus status = chunk.getPersistedStatus();
            if (status.getChunkType() != ChunkType.LEVELCHUNK) {
                if (this.isExistingChunkFull(pos)) {
                    return false;
                }
                if (status == ChunkStatus.EMPTY
                        && chunk.getAllStarts().values().stream().noneMatch(StructureStart::isValid)) {
                    return false;
                }
            }

            Profiler.get().incrementCounter("chunkSave");
            this.vanadium$store(pos, SerializableChunkData.copyOf(this.level, chunk));
            this.markPosition(pos, status.getChunkType());
            return true;
        } catch (Exception e) {
            this.vanadium$keepUnsaved(chunk);
            this.level.getServer().reportChunkSaveFailure(e, ((SimpleRegionStorage) (Object) this).storageInfo(), pos);
            return false;
        }
    }

    /**
     * Has the copy encoded and written in the background. The storage keeps a chunk's stores in order, whichever
     * encoder ends first.
     */
    @Unique
    private void vanadium$store(ChunkPos pos, SerializableChunkData data) {
        long chunk = pos.pack();
        KeptChunks.Encoding encoding = this.vanadium$kept.beginEncoding(chunk);
        if (!this.updatingChunkMap.containsKey(chunk) && !this.pendingUnloads.containsKey(chunk)) {
            // Vanilla's last save of a chunk that unloads.
            this.vanadium$kept.noteLeft(chunk);
        }

        SimpleRegionStorage storage = (SimpleRegionStorage) (Object) this;
        // Not before the copy, as vanilla does: it never takes back the count of one that fails, and after 128 of them
        // it only saves with the autosave.
        this.activeChunkWrites.incrementAndGet();
        try {
            storage.write(pos, () -> encoding.encode(data::write)).whenComplete((_, failure) -> {
                if (failure != null) {
                    // A storage that is closed never asks for the data. After a failed write it keeps the data itself.
                    encoding.fail();
                    this.level.getServer().reportChunkSaveFailure(failure, storage.storageInfo(), pos);
                }
                this.activeChunkWrites.decrementAndGet();
            });
        } catch (Throwable t) {
            encoding.fail();
            this.activeChunkWrites.decrementAndGet();
            throw t;
        }
    }

    /**
     * @author Vanadium
     * @reason for a position that nobody has looked at, vanilla reads the file while the server thread waits. There is
     *         none: a chunk only gets into memory through {@code scheduleChunkLoad}, which notes its type on the server
     *         thread first, also if there is no file or it can't be read
     */
    @Overwrite
    private boolean isExistingChunkFull(ChunkPos pos) {
        byte type = this.chunkTypeCache.get(pos.pack());
        if (type == 0) {
            // The chunk stays unsaved, because the file may have a full one that it must not replace.
            throw new IllegalStateException("Chunk " + pos + " was not loaded from the storage that should save it");
        }
        return type == 1;
    }

    /** Not before its time does vanilla try it again, or each tick would. An autosave and a flushed save do. */
    @Unique
    private void vanadium$keepUnsaved(ChunkAccess chunk) {
        chunk.markUnsaved();
        this.nextChunkSaveTime.put(chunk.getPos().pack(), Util.getMillis() + KeptChunks.RETRY_MILLIS);
    }

    @Inject(method = "processUnloads", at = @At("HEAD"))
    private void vanadium$retryCopies(BooleanSupplier haveTime, CallbackInfo ci) {
        this.vanadium$restoreUnencoded();

        LongList due = this.level.getServer().isStopped() ? this.vanadium$kept.takeAll()
                : this.vanadium$kept.takeDue(Util.getMillis());
        for (int i = 0; i < due.size(); i++) {
            long pos = due.getLong(i);
            ChunkHolder holder = this.pendingUnloads.get(pos);
            if (holder != null) {
                this.scheduleUnload(pos, holder);
            } else {
                // It is back in the world, and vanilla has forgotten that it is unsaved.
                this.vanadium$kept.release(pos);
                this.chunksToEagerlySave.add(pos);
            }
        }
    }

    /** Copies the chunk while it is still among those that can come back, and leaves it there until that is encoded. */
    @WrapOperation(method = "lambda$scheduleUnload$0", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectLinkedOpenHashMap;remove(JLjava/lang/Object;)Z"))
    private boolean vanadium$keepUnencoded(Long2ObjectLinkedOpenHashMap<ChunkHolder> unloads, long pos, Object holder,
            Operation<Boolean> original) {
        if (unloads.get(pos) == holder) {
            ChunkAccess chunk = ((ChunkHolder) holder).getLatestChunk();
            if (chunk != null && !this.vanadium$canLeave(pos, chunk)) {
                return false;
            }
        }

        boolean isRemoved = original.call(unloads, pos, holder);
        if (isRemoved) {
            this.vanadium$kept.noteLeft(pos);
        }
        return isRemoved;
    }

    @Unique
    private boolean vanadium$canLeave(long pos, ChunkAccess chunk) {
        // A server that stops waits until no chunk is left. One that has failed goes, and vanilla's save tries it last.
        boolean isStopped = this.level.getServer().isStopped();
        if (isStopped && this.vanadium$kept.isKept(pos) || this.vanadium$tryCopy(chunk)) {
            return !this.vanadium$kept.awaitEncoding(pos);
        }
        if (!isStopped) {
            this.vanadium$keep(pos);
        }
        return isStopped;
    }

    @Unique
    private void vanadium$keep(long pos) {
        this.vanadium$kept.keep(pos, Util.getMillis());
        if (this.vanadium$kept.hasTooMany()) {
            this.vanadium$stopServer("more than " + KeptChunks.MAX_KEPT + " chunks of "
                    + this.level.dimension().identifier() + " could not be saved and are kept in memory. Each is tried "
                    + "once more");
        }
    }

    /** As the command does. Chunks that are still kept stay so until the server has stopped ticking. */
    @Unique
    private void vanadium$stopServer(String reason) {
        MinecraftServer server = this.level.getServer();
        if (server.isRunning()) {
            LOGGER.error("The server stops, because {}. Other messages have the reasons", reason);
            server.halt(false);
        }
    }

    @Unique
    private boolean vanadium$tryCopy(ChunkAccess chunk) {
        try {
            // It also returns false for a chunk without changes, and for one that vanilla doesn't save.
            return this.save(chunk) || !chunk.isUnsaved();
        } catch (Throwable t) {
            // Whatever it is: if it got out, nothing would try the chunk again.
            LOGGER.error("Chunk {} of {} could not be copied", chunk.getPos(), this.level.dimension().identifier(), t);
            return false;
        }
    }

    /**
     * Vanilla's own save, after which the chunk is gone. It has something to do if the chunk has changed while it
     * unloads, and for one that has failed when the server stops.
     */
    @WrapOperation(method = "lambda$scheduleUnload$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z"))
    private boolean vanadium$noteLost(ChunkMap map, ChunkAccess chunk, Operation<Boolean> original) {
        boolean isCopied = false;
        try {
            isCopied = original.call(map, chunk);
            return isCopied;
        } finally {
            if (!isCopied && chunk.isUnsaved()) {
                this.vanadium$reportLost(chunk.getPos());
                // Vanilla still sees it in this tick, and would save it again without its block entities.
                chunk.tryMarkSaved();
            }
        }
    }

    @Unique
    private void vanadium$reportLost(ChunkPos pos) {
        LOGGER.error("Chunk {} of {} could not be saved before it was unloaded, and its last changes are lost", pos,
                this.level.dimension().identifier());
        this.vanadium$kept.noteLost();
        this.vanadium$stopServer("changes of a chunk were lost, and others could follow");
    }

    /**
     * The storage knows nothing of a chunk that could not be copied, so vanilla's flushed save would succeed without
     * it. Which encoders have failed is known only after the wait.
     */
    @WrapOperation(method = "saveAllChunks", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;join()Ljava/lang/Object;"))
    private @Nullable Object vanadium$failForLost(CompletableFuture<?> writes, Operation<@Nullable Object> original) {
        Object result;
        try {
            result = original.call(writes);
        } finally {
            this.vanadium$restoreUnencoded();
        }

        int lost = this.vanadium$kept.takeLost();
        if (lost > 0) {
            throw new IllegalStateException("The last changes of " + lost
                    + " chunks were lost. Earlier messages have the reasons");
        }
        return result;
    }

    @Override
    public Collection<ChunkHolder> vanadium$visibleChunks() {
        return this.visibleChunkMap.values();
    }

    @Override
    public Collection<ChunkHolder> vanadium$unloadingChunks() {
        return this.pendingUnloads.values();
    }

    @Override
    public boolean vanadium$isHeld(ChunkHolder holder) {
        long pos = holder.getPos().pack();
        return this.updatingChunkMap.get(pos) == holder || this.pendingUnloads.get(pos) == holder;
    }

    @Override
    public boolean vanadium$save(ChunkAccess chunk) {
        return this.save(chunk);
    }

    @Override
    public void vanadium$restoreUnencoded() {
        KeptChunks.Encoding failed;
        while ((failed = this.vanadium$kept.pollFailed()) != null) {
            long pos = failed.chunk();
            if (failed.hasLeft()) {
                this.vanadium$reportLost(ChunkPos.unpack(pos));
                continue;
            }

            ChunkHolder unloading = this.pendingUnloads.get(pos);
            ChunkHolder holder = unloading != null ? unloading : this.updatingChunkMap.get(pos);
            // By now it can be another object than the one that was copied, if generation has finished the chunk.
            this.vanadium$keepUnsaved(Objects.requireNonNull(holder.getLatestChunk()));
            if (unloading != null) {
                this.vanadium$keep(pos);
            }
        }
    }

    @Override
    public int vanadium$takeLost() {
        return this.vanadium$kept.takeLost();
    }

    @Override
    public void vanadium$processUnloads(BooleanSupplier haveTime) {
        this.processUnloads(haveTime);
    }
}
