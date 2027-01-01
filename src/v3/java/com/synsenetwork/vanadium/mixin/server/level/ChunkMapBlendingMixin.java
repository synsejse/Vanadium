package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.blending.OldTerrainAccess;
import com.synsenetwork.vanadium.mixin.world.level.levelgen.blending.BlendingRangeAccessor;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.CompletableFuture;

/**
 * Vanilla begins the biomes and the terrain of a new chunk by waiting until up to four region files are searched for
 * old terrain, on the one thread that all new chunks of the level need. Here only that step of that chunk waits.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapBlendingMixin {
    @Shadow
    @Final
    private ChunkTaskDispatcher worldgenTaskDispatcher;

    /** A step that had to wait goes on where vanilla runs all steps, because blending reads and updates neighbours. */
    @WrapMethod(method = "applyStep")
    private CompletableFuture<ChunkAccess> vanadium$awaitOldTerrain(GenerationChunkHolder holder, ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache, Operation<CompletableFuture<ChunkAccess>> original) {
        if (!vanadium$blends(step)) {
            return original.call(holder, step, cache);
        }

        ChunkPos pos = holder.getPos();
        return ((OldTerrainAccess) ((SimpleRegionStorage) (Object) this).chunkScanner()).vanadium$oldTerrain()
                .whenKnown(pos, BlendingRangeAccessor.vanadium$range(),
                        command -> this.worldgenTaskDispatcher.submit(command, pos.pack(), holder::getQueueLevel),
                        () -> original.call(holder, step, cache));
    }

    /** Whether vanilla asks for a blender in it. A chunk that is only loaded takes other steps to the same status. */
    @Unique
    private static boolean vanadium$blends(ChunkStep step) {
        ChunkStatus status = step.targetStatus();
        return (status == ChunkStatus.BIOMES || status == ChunkStatus.TERRAIN)
                && step == ChunkPyramid.GENERATION_PYRAMID.getStepTo(status);
    }
}
