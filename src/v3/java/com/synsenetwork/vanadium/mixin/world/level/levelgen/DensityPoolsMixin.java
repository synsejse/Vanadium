package com.synsenetwork.vanadium.mixin.world.level.levelgen;

import com.synsenetwork.vanadium.generation.DensityPools;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Each biome and terrain job borrows its scratch buffers here, and in vanilla may wait for another one or for the
 * level's tick, which looks through all of them under the same lock.
 */
@Mixin(RandomState.class)
public abstract class DensityPoolsMixin {
    @Unique
    private DensityPools vanadium$densityPools;

    /** Vanilla's constructor borrows none. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createDensityPools(CallbackInfo ci) {
        this.vanadium$densityPools = new DensityPools();
    }

    /**
     * @author Vanadium
     * @reason the buffers are in {@link DensityPools}, and vanilla's list stays empty
     */
    @Overwrite
    public DensityBufferPool acquireDensityBufferPool() {
        return this.vanadium$densityPools.acquire();
    }

    /**
     * @author Vanadium
     * @reason the buffers are in {@link DensityPools}, and vanilla's list stays empty
     */
    @Overwrite
    public void releaseDensityBufferPool(DensityBufferPool pool) {
        this.vanadium$densityPools.release(pool);
    }

    /**
     * @author Vanadium
     * @reason the buffers are in {@link DensityPools}, and vanilla's list stays empty
     */
    @Overwrite
    public void garbageCollect() {
        this.vanadium$densityPools.collectGarbage();
    }
}
