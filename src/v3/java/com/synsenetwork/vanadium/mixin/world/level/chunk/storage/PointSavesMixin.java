package com.synsenetwork.vanadium.mixin.world.level.chunk.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.serialization.DataResult;
import com.synsenetwork.vanadium.save.FailedSaves;
import com.synsenetwork.vanadium.save.PointSavesAccess;
import com.synsenetwork.vanadium.save.SaveLimitAccess;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Gives a flushed save the points of interest. Vanilla leaves out a section that it can't encode, logs that and takes
 * the chunk for saved. It also forgets a chunk's changes before it copies them, so an exception would lose them and end
 * the tick. Here such a chunk is noted until a copy works, also when it has left the world: its points of interest stay
 * in memory, and its file keeps the last complete copy. Each save of all chunks tries it again and each flush reports
 * it. With too many of them the server stops.
 */
@Mixin(SectionStorage.class)
public abstract class PointSavesMixin implements PointSavesAccess, SaveLimitAccess {
    @Shadow
    @Final
    private static Logger LOGGER;

    @Shadow
    @Final
    private SimpleRegionStorage simpleRegionStorage;

    /** Packed chunk positions. */
    @Shadow
    @Final
    private LongLinkedOpenHashSet dirtyChunks;

    /** Not in {@link #dirtyChunks}, which a server that stops empties before it goes on. */
    @Unique
    private FailedSaves vanadium$failed;

    /** Null until the level has been created. */
    @Unique
    private @Nullable Consumer<String> vanadium$stop;

    @Shadow
    public abstract void flushAll();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createFailed(CallbackInfo ci) {
        this.vanadium$failed = new FailedSaves();
    }

    @WrapMethod(method = "writeChunk(Lnet/minecraft/world/level/ChunkPos;)V")
    private void vanadium$keepFailed(ChunkPos pos, Operation<Void> original) {
        boolean isCopied = false;
        try {
            original.call(pos);
            isCopied = true;
        } catch (RuntimeException e) {
            LOGGER.error("The points of interest of chunk {} in {} could not be copied. They stay in memory and are "
                    + "tried again", pos, this.simpleRegionStorage.storageInfo(), e);
        } finally {
            if (isCopied) {
                this.vanadium$failed.noteSaved(pos.pack());
            } else {
                this.vanadium$failed.noteFailed(pos.pack(), Util.getMillis());
                if (this.vanadium$failed.hasTooMany() && this.vanadium$stop != null) {
                    this.vanadium$stop.accept("the points of interest of more than " + FailedSaves.MAX_FAILED
                            + " chunks could not be copied");
                }
            }
        }
    }

    /** Ends the copy at a section that can't be encoded: without it, the chunk would replace a complete one. */
    @WrapOperation(method = "writeChunk(Lnet/minecraft/world/level/ChunkPos;Lcom/mojang/serialization/DynamicOps;)"
            + "Lcom/mojang/serialization/Dynamic;", at = @At(value = "INVOKE",
            target = "Lcom/mojang/serialization/DataResult;resultOrPartial(Ljava/util/function/Consumer;)"
                    + "Ljava/util/Optional;"))
    private Optional<?> vanadium$requireComplete(DataResult<?> section, Consumer<String> onError,
            Operation<Optional<?>> original) {
        section.getOrThrow();
        return original.call(section, onError);
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void vanadium$retryFailed(BooleanSupplier haveTime, CallbackInfo ci) {
        if (this.vanadium$failed.isFirstDue(Util.getMillis())) {
            this.dirtyChunks.add(this.vanadium$failed.first());
        }
    }

    /** One that changes again and again would fail each time. It stays noted, so it has its turn later. */
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/storage/SectionStorage;writeChunk("
                    + "Lnet/minecraft/world/level/ChunkPos;)V"))
    private void vanadium$spaceRetries(SectionStorage<?, ?> storage, ChunkPos pos, Operation<Void> original) {
        if (this.vanadium$failed.mayTry(pos.pack(), Util.getMillis())) {
            original.call(storage, pos);
        }
    }

    /** Also for a server that stops. */
    @Inject(method = "flushAll", at = @At("HEAD"))
    private void vanadium$retryAllFailed(CallbackInfo ci) {
        this.dirtyChunks.addAll(this.vanadium$failed.chunks());
    }

    @Override
    public void vanadium$onTooManyKept(Consumer<String> stop) {
        this.vanadium$stop = stop;
    }

    @Override
    public void vanadium$writeAll() {
        this.flushAll();
    }

    @Override
    public LongSet vanadium$incomplete() {
        return this.vanadium$failed.chunks();
    }

    @Override
    public SimpleRegionStorage vanadium$files() {
        return this.simpleRegionStorage;
    }
}
