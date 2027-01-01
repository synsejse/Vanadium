package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps the terrain that turns read in step with the live chunk. */
@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin {
    @Shadow
    @Final
    private Level level;

    /**
     * Vanilla sets this to false only once the chunk can't come back, and before it saves the chunk. One that merely
     * lost its tickets may still be revived as the same object.
     */
    @Inject(method = "setLoaded", at = @At("TAIL"))
    private void vanadium$publishLoaded(boolean loaded, CallbackInfo ci) {
        if (!(this.level instanceof ServerLevel serverLevel)) {
            return;
        }
        WorldSimulation simulation = WorldSimulation.of(serverLevel);
        if (simulation == null) {
            return;
        }

        LevelChunk chunk = (LevelChunk) (Object) this;
        if (loaded) {
            simulation.columns().admit(chunk);
        } else {
            simulation.machines().unload(chunk);
            simulation.columns().unload(chunk);
        }
    }

    /**
     * Publishes the block once it is complete, because its shape can depend on its block entity. Vanilla returns null
     * if nothing changed, or if the block was replaced again from its own callbacks. Then that inner call gets here.
     */
    @WrapMethod(method = "setBlockState")
    private @Nullable BlockState vanadium$publishBlock(BlockPos pos, BlockState state, int flags,
            Operation<@Nullable BlockState> original) {
        BlockState replaced = original.call(pos, state, flags);
        if (replaced != null && this.level instanceof ServerLevel serverLevel) {
            WorldSimulation simulation = WorldSimulation.of(serverLevel);
            if (simulation != null) {
                simulation.columns().update(pos);
            }
        }
        return replaced;
    }
}
