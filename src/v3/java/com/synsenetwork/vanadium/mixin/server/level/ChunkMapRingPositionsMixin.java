package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.structure.ChunkDispatcher;
import com.synsenetwork.vanadium.structure.RingPositionsAccess;
import com.synsenetwork.vanadium.structure.StructureStarts;
import com.synsenetwork.vanadium.structure.StructureStartsAccess;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;

/**
 * Vanilla holds the one thread that all new chunks of a level need until the strongholds have their places. Here only
 * the step that places structures waits. The level can't close meanwhile, because its chunk is still being generated.
 * The same step asks here which starts a worker may create.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapRingPositionsMixin implements StructureStartsAccess {
    @Shadow
    @Final
    public ServerLevel level;

    @Shadow
    @Final
    private ChunkTaskDispatcher worldgenTaskDispatcher;

    @Shadow
    @Final
    private ChunkGeneratorStructureState chunkGeneratorState;

    @Shadow
    @Final
    private WorldGenContext worldGenContext;

    @Unique
    private StructureStarts vanadium$structureStarts;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$listStructures(CallbackInfo ci) {
        this.vanadium$structureStarts = new StructureStarts(this.level.dimension(), this.worldGenContext.generator(),
                this.chunkGeneratorState);
    }

    @Override
    public StructureStarts vanadium$structureStarts() {
        return this.vanadium$structureStarts;
    }

    @Override
    public ChunkDispatcher vanadium$dispatcher(GenerationChunkHolder holder) {
        return command ->
                this.worldgenTaskDispatcher.submit(command, holder.getPos().pack(), holder::getQueueLevel);
    }

    /** A chunk that is only loaded takes another step to the same status, which places nothing. */
    @WrapMethod(method = "applyStep")
    private CompletableFuture<ChunkAccess> vanadium$awaitRingPositions(GenerationChunkHolder holder, ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache, Operation<CompletableFuture<ChunkAccess>> original) {
        if (step != ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.STRUCTURE_STARTS)) {
            return original.call(holder, step, cache);
        }

        return ((RingPositionsAccess) this.chunkGeneratorState).vanadium$ringPositions().whenKnown(
                this.vanadium$dispatcher(holder)::dispatch, () -> original.call(holder, step, cache));
    }
}
