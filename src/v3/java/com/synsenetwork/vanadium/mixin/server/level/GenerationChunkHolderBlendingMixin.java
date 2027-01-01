package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.blending.OldTerrain;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * Vanilla reports every step that fails as a crash and leaves the chunk's future open. One that {@link OldTerrain}
 * cancels because the level closes is an unloaded chunk.
 */
@Mixin(GenerationChunkHolder.class)
public abstract class GenerationChunkHolderBlendingMixin {
    @Shadow
    private CompletableFuture<ChunkResult<ChunkAccess>> getOrCreateFuture(ChunkStatus status) {
        throw new AssertionError();
    }

    @WrapOperation(method = "applyStep", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;handle(Ljava/util/function/BiFunction;)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkResult<ChunkAccess>> vanadium$endCancelledStep(
            CompletableFuture<ChunkAccess> running,
            BiFunction<ChunkAccess, Throwable, ChunkResult<ChunkAccess>> vanilla,
            Operation<CompletableFuture<ChunkResult<ChunkAccess>>> original, @Local(argsOnly = true) ChunkStep step) {
        BiFunction<ChunkAccess, Throwable, ChunkResult<ChunkAccess>> end = (chunk, failure) -> {
            if (!(failure instanceof CancellationException)) {
                return vanilla.apply(chunk, failure);
            }
            this.getOrCreateFuture(step.targetStatus()).complete(GenerationChunkHolder.UNLOADED_CHUNK);
            return GenerationChunkHolder.UNLOADED_CHUNK;
        };
        return original.call(running, end);
    }
}
