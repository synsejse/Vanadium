package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.decoration.OreLayer;
import com.synsenetwork.vanadium.decoration.OreLayerAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Vanilla has nothing between terrain and features. Here the ores wait in between, outside the blocks it may save. */
@Mixin(ProtoChunk.class)
public abstract class DecorationLayerMixin implements OreLayerAccess {
    @Unique
    private @Nullable OreLayer vanadium$oreLayer;

    @Override
    public @Nullable OreLayer vanadium$oreLayer() {
        return this.vanadium$oreLayer;
    }

    @Override
    public void vanadium$setOreLayer(@Nullable OreLayer layer) {
        this.vanadium$oreLayer = layer;
    }
}
