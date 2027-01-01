package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.structure.RingPositionsAccess;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.concurrent.CompletableFuture;

/**
 * Vanilla holds the one thread that all new chunks of a level need until the strongholds have their places. Here only
 * the step that places structures waits. The level can't close meanwhile, because its chunk is still being generated.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapRingPositionsMixin {
    @Shadow
    @Final
    private ChunkTaskDispatcher worldgenTaskDispatcher;

    @Shadow
    @Final
    private ChunkGeneratorStructureState chunkGeneratorState;

    /** A chunk that is only loaded takes another step to the same status, which places nothing. */
    @WrapMethod(method = "applyStep")
    private CompletableFuture<ChunkAccess> vanadium$awaitRingPositions(GenerationChunkHolder holder, ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache, Operation<CompletableFuture<ChunkAccess>> original) {
        if (step != ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.STRUCTURE_STARTS)) {
            return original.call(holder, step, cache);
        }

        return ((RingPositionsAccess) this.chunkGeneratorState).vanadium$ringPositions().whenKnown(
                command -> this.worldgenTaskDispatcher.submit(command, holder.getPos().pack(), holder::getQueueLevel),
                () -> original.call(holder, step, cache));
    }
}
