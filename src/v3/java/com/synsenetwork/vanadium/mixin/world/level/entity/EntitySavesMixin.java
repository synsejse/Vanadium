package com.synsenetwork.vanadium.mixin.world.level.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.mixin.world.level.chunk.storage.EntityStorageAccessor;
import com.synsenetwork.vanadium.save.EntitySavesAccess;
import com.synsenetwork.vanadium.save.FailedSaves;
import com.synsenetwork.vanadium.save.SaveLimitAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.util.Util;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.entity.ChunkEntities;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

/**
 * Lets a flushed save go through the entities chunk by chunk, where vanilla's {@code saveAll} waits for the disk until
 * it has them all. Vanilla also takes entities that can't be read for ones that are still being read.
 *
 * <p>In vanilla, entities that can't be copied end the tick, or the save with all chunks after theirs. Here they stay
 * in memory, also when their chunk has left the world, and are tried again until a copy works. The other chunks are
 * saved, and the save fails at its end. With too many chunks whose entities can't be saved the server stops.
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class EntitySavesMixin<T extends EntityAccess> implements EntitySavesAccess, SaveLimitAccess {
    @Shadow
    @Final
    private static Logger LOGGER;

    @Shadow
    @Final
    private EntityPersistentStorage<T> permanentStorage;

    @Shadow
    @Final
    private Long2ObjectMap<Visibility> chunkVisibility;

    /** Packed positions of chunks whose file can't be read. Any thread that reads adds to it. */
    @Unique
    private Set<Long> vanadium$unreadable;

    /** Chunks whose entities could not be copied. They count as loaded, so who comes back gets what is in memory. */
    @Unique
    private FailedSaves vanadium$failed;

    /** Chunks that the save of all chunks that is running, or was the last one, had to leave out. */
    @Unique
    private LongSet vanadium$leftOut;

    /** Null until the level has been created. Any thread that reads uses it. */
    @Unique
    private volatile @Nullable Consumer<String> vanadium$stop;

    /** Why the last chunk was not copied, or null if nothing failed. */
    @Unique
    private @Nullable RuntimeException vanadium$copyFailure;

    /** Of earlier copies, which the storage reports only once. Null outside of {@code saveAll} and if none failed. */
    @Unique
    private @Nullable RuntimeException vanadium$writeFailure;

    @Shadow
    public abstract void processPendingLoads();

    @Shadow
    private LongSet getAllChunksToSave() {
        throw new AssertionError();
    }

    @Shadow
    private boolean processChunkUnload(long chunkKey) {
        throw new AssertionError();
    }

    @Shadow
    private boolean storeChunkSections(long chunkPos, Consumer<T> savedEntityVisitor) {
        throw new AssertionError();
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createNotes(CallbackInfo ci) {
        this.vanadium$unreadable = ConcurrentHashMap.newKeySet();
        this.vanadium$failed = new FailedSaves();
        this.vanadium$leftOut = new LongOpenHashSet();
    }

    @WrapOperation(method = "requestChunkLoad", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntityPersistentStorage;loadEntities("
                    + "Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkEntities<T>> vanadium$noteUnreadable(EntityPersistentStorage<T> storage,
            ChunkPos pos, Operation<CompletableFuture<ChunkEntities<T>>> original) {
        CompletableFuture<ChunkEntities<T>> loading = original.call(storage, pos);
        loading.whenComplete((_, failure) -> {
            if (failure != null) {
                this.vanadium$unreadable.add(pos.pack());
                // What enters such a chunk can't be saved either.
                if (this.vanadium$unreadable.size() > FailedSaves.MAX_FAILED) {
                    this.vanadium$stopServer("the saved entities of more than " + FailedSaves.MAX_FAILED
                            + " chunks could not be read, so those that are there can't be saved");
                }
            }
        });
        return loading;
    }

    @Unique
    private void vanadium$stopServer(String reason) {
        Consumer<String> stop = this.vanadium$stop;
        if (stop != null) {
            stop.accept(reason);
        }
    }

    @WrapOperation(method = "storeChunkSections", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntityPersistentStorage;storeEntities("
                    + "Lnet/minecraft/world/level/entity/ChunkEntities;)V"))
    private void vanadium$noteFailedCopy(EntityPersistentStorage<T> storage, ChunkEntities<T> entities,
            Operation<Void> original) {
        try {
            original.call(storage, entities);
        } catch (RuntimeException e) {
            this.vanadium$copyFailure = e;
            throw e;
        }
    }

    /**
     * For vanilla, a chunk that returns false isn't done, so it neither unloads nor forgets the entities. What is
     * thrown after the copy, while they unload, is not for here: the next copy would be without those that are gone.
     */
    @WrapMethod(method = "storeChunkSections")
    private boolean vanadium$keepFailed(long chunk, Consumer<T> savedEntityVisitor, Operation<Boolean> original) {
        this.vanadium$copyFailure = null;
        boolean isStored;
        try {
            isStored = original.call(chunk, savedEntityVisitor);
        } catch (RuntimeException e) {
            if (e != this.vanadium$copyFailure) {
                throw e;
            }
            LOGGER.error("The entities of chunk {} could not be copied. They stay in memory and are tried again",
                    ChunkPos.unpack(chunk), e);
            this.vanadium$failed.noteFailed(chunk, Util.getMillis());
            this.vanadium$leftOut.add(chunk);
            if (this.vanadium$failed.hasTooMany()) {
                this.vanadium$stopServer("the entities of more than " + FailedSaves.MAX_FAILED
                        + " chunks could not be copied");
            }
            return false;
        }

        if (isStored) {
            this.vanadium$failed.noteSaved(chunk);
        }
        return isStored;
    }

    /** Vanilla asks for each of them in every tick. */
    @WrapOperation(method = "processUnloads", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;removeIf(Ljava/util/function/LongPredicate;)Z"))
    private boolean vanadium$spaceRetries(LongSet chunksToUnload, LongPredicate unload,
            Operation<Boolean> original) {
        long nowMillis = Util.getMillis();
        LongPredicate unloadDue = chunk -> this.vanadium$failed.mayTry(chunk, nowMillis) && unload.test(chunk);
        return original.call(chunksToUnload, unloadDue);
    }

    @WrapMethod(method = "autoSave")
    private void vanadium$failAutoSave(Operation<Void> original) {
        this.vanadium$leftOut.clear();
        original.call();
        this.vanadium$throwIfLeftOut();
    }

    @WrapMethod(method = "saveAll")
    private void vanadium$failSaveAll(Operation<Void> original) {
        this.vanadium$leftOut.clear();
        this.vanadium$writeFailure = null;
        original.call();
        this.vanadium$throwIfLeftOut();
    }

    @Unique
    private void vanadium$throwIfLeftOut() {
        RuntimeException writeFailure = this.vanadium$writeFailure;
        this.vanadium$writeFailure = null;
        if (writeFailure != null || !this.vanadium$leftOut.isEmpty()) {
            throw new IllegalStateException("The entities of " + this.vanadium$leftOut.size() + " chunks were not "
                    + "saved" + (writeFailure == null ? "" : ", and some could not be written")
                    + ". Earlier messages have the reasons", writeFailure);
        }
    }

    /** Vanilla waits for the writes before it copies anything, and one that failed would be the end of it. */
    @WrapOperation(method = "saveAll", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntityPersistentStorage;flush(Z)V"))
    private void vanadium$goOnAfterFailedWrite(EntityPersistentStorage<T> storage, boolean flushStorage,
            Operation<Void> original) {
        try {
            original.call(storage, flushStorage);
        } catch (RuntimeException e) {
            if (this.vanadium$writeFailure == null) {
                this.vanadium$writeFailure = e;
            } else {
                this.vanadium$writeFailure.addSuppressed(e);
            }
        }
    }

    /** Closing the files tries failed writes again. Vanilla doesn't get there if the save before that fails. */
    @WrapOperation(method = "close", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;saveAll()V"))
    private void vanadium$closeAnyway(PersistentEntitySectionManager<T> manager, Operation<Void> original) {
        try {
            original.call(manager);
        } catch (RuntimeException e) {
            try {
                this.permanentStorage.close();
            } catch (IOException | RuntimeException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }

    /**
     * For who waits, such as a server that stops. Vanilla tries a chunk whose entities can't be read again and again,
     * and never gets to the end. The same would go for those that can't be copied.
     */
    @WrapOperation(method = "saveAll", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;isEmpty()Z"))
    private boolean vanadium$leaveOutFailed(LongSet chunksToSave, Operation<Boolean> original) {
        for (LongIterator chunks = chunksToSave.iterator(); chunks.hasNext();) {
            long chunk = chunks.nextLong();
            if (this.vanadium$leftOut.contains(chunk)) {
                chunks.remove();
            } else if (this.vanadium$isUnreadable(chunk)) {
                chunks.remove();
                this.vanadium$leftOut.add(chunk);
                LOGGER.error("The entities in chunk {} were not saved, because those in its file can't be read and "
                        + "would be lost", ChunkPos.unpack(chunk));
            }
        }
        return original.call(chunksToSave);
    }

    @Override
    public void vanadium$onTooManyKept(Consumer<String> stop) {
        this.vanadium$stop = stop;
    }

    @Override
    public LongSet vanadium$chunksToSave() {
        return this.getAllChunksToSave();
    }

    @Override
    public void vanadium$admitLoaded(long deadlineNanos) {
        ConsecutiveExecutor read = ((EntityStorageAccessor) this.permanentStorage).vanadium$deserializer();
        do {
            read.run();
        } while (read.size() > 0 && System.nanoTime() - deadlineNanos < 0);
        this.processPendingLoads();
    }

    @Override
    public boolean vanadium$save(long chunk) {
        boolean isSaved = this.chunkVisibility.get(chunk) == Visibility.HIDDEN ? this.processChunkUnload(chunk)
                : this.storeChunkSections(chunk, _ -> {
                });
        if (!isSaved && this.vanadium$copyFailure != null) {
            throw this.vanadium$copyFailure;
        }
        return isSaved;
    }

    @Override
    public boolean vanadium$isUnreadable(long chunk) {
        return this.vanadium$unreadable.contains(chunk);
    }

    @Override
    public SimpleRegionStorage vanadium$files() {
        return ((EntityStorageAccessor) this.permanentStorage).vanadium$files();
    }
}
