package com.synsenetwork.vanadium.boundary.mixin.world.level.chunk;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * For a chunk that a worker got hold of without asking the level. New terrain is a {@code ProtoChunk}, which has no
 * guard. Biomes, heights and structures have none either: terrain next to a loaded chunk reads them from it.
 */
@Mixin(LevelChunk.class)
public abstract class LevelChunkGuardMixin {
    @Inject(method = "getBlockState", at = @At("HEAD"))
    private void vanadium$guardBlock(CallbackInfoReturnable<BlockState> cir) {
        WorkerBoundary.keepOut("LevelChunk.getBlockState");
    }

    @Inject(method = "getFluidState(III)Lnet/minecraft/world/level/material/FluidState;", at = @At("HEAD"))
    private void vanadium$guardFluid(CallbackInfoReturnable<FluidState> cir) {
        WorkerBoundary.keepOut("LevelChunk.getFluidState");
    }

    @Inject(method = "setBlockState", at = @At("HEAD"))
    private void vanadium$guardBlockChange(CallbackInfoReturnable<BlockState> cir) {
        WorkerBoundary.keepOut("LevelChunk.setBlockState");
    }

    @Inject(method = "getBlockEntity(Lnet/minecraft/core/BlockPos;"
            + "Lnet/minecraft/world/level/chunk/LevelChunk$EntityCreationType;)"
            + "Lnet/minecraft/world/level/block/entity/BlockEntity;", at = @At("HEAD"))
    private void vanadium$guardBlockEntity(CallbackInfoReturnable<BlockEntity> cir) {
        WorkerBoundary.keepOut("LevelChunk.getBlockEntity");
    }

    @Inject(method = "setBlockEntity", at = @At("HEAD"))
    private void vanadium$guardBlockEntityChange(CallbackInfo ci) {
        WorkerBoundary.keepOut("LevelChunk.setBlockEntity");
    }

    @Inject(method = "removeBlockEntity", at = @At("HEAD"))
    private void vanadium$guardBlockEntityRemoval(CallbackInfo ci) {
        WorkerBoundary.keepOut("LevelChunk.removeBlockEntity");
    }
}
