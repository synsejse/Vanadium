package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.light.LightEngineAccess;
import com.synsenetwork.vanadium.light.LightTurns;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Tells {@link LightTurns} how far down the sky shone before a block changed. Vanilla forgets that here, right before
 * {@link LightEditMixin} offers the change, and all between the old and the new height gets or loses light.
 */
@Mixin(LevelChunk.class)
public abstract class SkyLightEditMixin {
    /** @param x 0 to 15 in the chunk, as z */
    @WrapOperation(method = "setBlockState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/lighting/ChunkSkyLightSources;"
                    + "update(Lnet/minecraft/world/level/BlockGetter;III)Z"))
    private boolean vanadium$noteSky(ChunkSkyLightSources sources, BlockGetter chunk, int x, int y, int z,
            Operation<Boolean> original, @Local(argsOnly = true) BlockPos pos) {
        int lowestBefore = sources.getLowestSourceY(x, z);
        boolean changed = original.call(sources, chunk, x, y, z);

        LightTurns turns = ((LevelChunk) (Object) this).getLevel().getChunkSource().getLightEngine()
                instanceof LightEngineAccess access ? access.vanadium$lightTurns() : null;
        if (turns != null) {
            turns.noteSky(pos, lowestBefore, sources.getLowestSourceY(x, z));
        }
        return changed;
    }
}
