package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.mixin.world.level.levelgen.TerrainFluidsAccessor;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The first chunks of a level all ask for the generator's fluids at once, and in vanilla wait for the one that makes
 * them. They are made here, before the level can generate a chunk. The constructor has read the generator's settings
 * by then, so those are bound.
 */
@Mixin(ChunkMap.class)
public abstract class TerrainFluidsMixin {
    @Shadow
    @Final
    private WorldGenContext worldGenContext;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$prepareFluids(CallbackInfo ci) {
        if (this.worldGenContext.generator() instanceof TerrainFluidsAccessor noise) {
            noise.vanadium$fluids().get();
        }
    }
}
