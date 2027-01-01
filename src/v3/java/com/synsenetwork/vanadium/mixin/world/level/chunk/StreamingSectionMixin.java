package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.streaming.StreamingSectionAccess;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Counts what changes in a section. It is counted here and not in the chunk, which mods can bypass and which isn't told
 * of new biomes.
 */
@Mixin(LevelChunkSection.class)
public abstract class StreamingSectionMixin implements StreamingSectionAccess {
    @Unique
    private int vanadium$edits;

    @Override
    public int vanadium$edits() {
        return this.vanadium$edits;
    }

    /** The other method of this name ends here as well. */
    @ModifyReturnValue(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)"
            + "Lnet/minecraft/world/level/block/state/BlockState;", at = @At("RETURN"))
    private BlockState vanadium$noteBlock(BlockState previous, @Local(argsOnly = true) BlockState state) {
        if (previous != state) {
            this.vanadium$edits++;
        }
        return previous;
    }

    @Inject(method = "fillBiomesFromNoise", at = @At("TAIL"))
    private void vanadium$noteBiomes(CallbackInfo ci) {
        this.vanadium$edits++;
    }
}
