package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla's dust is never between two states when its chunk is saved. Ours can wait for a turn then. */
@Mixin(LevelChunk.class)
public abstract class NotedWiresMixin {
    @Shadow
    @Final
    private Level level;

    @Shadow
    @Final
    @Mutable
    private LevelChunkTicks<Block> blockTicks;

    @Inject(method = "getTicksForSerialization", at = @At("RETURN"))
    private void vanadium$packWires(long currentTick, CallbackInfoReturnable<ChunkAccess.PackedTicks> cir) {
        WorldSimulation simulation =
                this.level instanceof ServerLevel serverLevel ? WorldSimulation.of(serverLevel) : null;
        if (simulation != null) {
            simulation.redstone().packNoted(((LevelChunk) (Object) this).getPos(), cir.getReturnValue().blocks());
        }
    }

    /** Vanilla only calls this with true for a chunk that it has just made, and registers its ticks after that. */
    @Inject(method = "setLoaded", at = @At("HEAD"))
    private void vanadium$resumeWires(boolean loaded, CallbackInfo ci) {
        WorldSimulation simulation =
                loaded && this.level instanceof ServerLevel serverLevel ? WorldSimulation.of(serverLevel) : null;
        if (simulation != null) {
            this.blockTicks = simulation.redstone().resume(this.blockTicks, this.level.getGameTime());
        }
    }
}
