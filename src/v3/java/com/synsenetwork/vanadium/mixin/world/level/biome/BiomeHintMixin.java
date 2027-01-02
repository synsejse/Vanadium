package com.synsenetwork.vanadium.mixin.world.level.biome;

import com.synsenetwork.vanadium.locate.BiomeHintAccess;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Lets a search that changes its worker take along what vanilla keeps for each thread. */
@Mixin(targets = "net.minecraft.world.level.biome.Climate$RTree")
public abstract class BiomeHintMixin implements BiomeHintAccess {
    /** Of a leaf of the tree, whose class is private. */
    @Shadow
    @Final
    private ThreadLocal<@Nullable Object> lastResult;

    @Override
    public @Nullable Object vanadium$biomeHint() {
        return this.lastResult.get();
    }

    @Override
    public void vanadium$setBiomeHint(@Nullable Object hint) {
        this.lastResult.set(hint);
    }
}
