package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.fluid.FluidTurns;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A fluid tick that vanilla has taken from its queue is done before anything is saved. Ours can wait for a turn. */
@Mixin(LevelChunk.class)
public abstract class ChunkFluidTurnsMixin {
    @Shadow
    @Final
    private Level level;

    @Inject(method = "getTicksForSerialization", at = @At("RETURN"))
    private void vanadium$packFlows(long currentTick, CallbackInfoReturnable<ChunkAccess.PackedTicks> cir) {
        WorldSimulation simulation =
                this.level instanceof ServerLevel serverLevel ? WorldSimulation.of(serverLevel) : null;
        if (simulation != null) {
            simulation.fluids().packFlows(((LevelChunk) (Object) this).getPos(), cir.getReturnValue().fluids());
        }
    }

    /** Vanilla sets this to false before it saves the chunk for the last time and lets go of its scheduled ticks. */
    @Inject(method = "setLoaded", at = @At("HEAD"))
    private void vanadium$handBackFlows(boolean loaded, CallbackInfo ci) {
        WorldSimulation simulation =
                !loaded && this.level instanceof ServerLevel serverLevel ? WorldSimulation.of(serverLevel) : null;
        if (simulation == null) {
            return;
        }

        LevelChunk chunk = (LevelChunk) (Object) this;
        FluidTurns fluids = simulation.fluids();
        long position = chunk.getPos().pack();
        if (fluids.hasFlows(position)) {
            chunk.markUnsaved();
            fluids.unload(position);
        }
    }
}
