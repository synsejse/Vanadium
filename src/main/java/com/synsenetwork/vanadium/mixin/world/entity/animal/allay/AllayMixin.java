package com.synsenetwork.vanadium.mixin.world.entity.animal.allay;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.animal.allay.Allay;
import org.spongepowered.asm.mixin.Mixin;

/** An allay starts and stops dancing after the wave. */
@Mixin(Allay.class)
public abstract class AllayMixin {
    /**
     * Called inside the monitor of a listener registry. Dancing would wait there for the allay's own tick, which may
     * need that monitor.
     */
    @WrapMethod(method = "setJukeboxPlaying")
    private void vanadium$danceAfterWave(BlockPos jukebox, boolean isPlaying, Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(jukebox, isPlaying));
    }
}
