package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.generation.TerrainStatesAccess;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Vanilla locks and unlocks a semaphore and a lock for each block that is set. The thread that has the detector
 * through {@link TerrainWrites} doesn't ask it again. Redirects, because they allocate nothing per block.
 */
@Mixin(PalettedContainer.class)
public abstract class TerrainStatesMixin implements TerrainStatesAccess {
    @Unique
    private @Nullable TerrainWrites vanadium$terrainWrites;

    @Override
    public @Nullable TerrainWrites vanadium$terrainWrites() {
        return this.vanadium$terrainWrites;
    }

    @Override
    public void vanadium$setTerrainWrites(@Nullable TerrainWrites writes) {
        this.vanadium$terrainWrites = writes;
    }

    @Redirect(method = "acquire", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/ThreadingDetector;checkAndLock()V"))
    private void vanadium$lockUnlessOwned(ThreadingDetector detector) {
        TerrainWrites writes = this.vanadium$terrainWrites;
        if (writes == null || !writes.isCallers()) {
            detector.checkAndLock();
        }
    }

    @Redirect(method = "release", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/ThreadingDetector;checkAndUnlock()V"))
    private void vanadium$unlockUnlessOwned(ThreadingDetector detector) {
        TerrainWrites writes = this.vanadium$terrainWrites;
        if (writes == null || !writes.isCallers()) {
            detector.checkAndUnlock();
        }
    }
}
