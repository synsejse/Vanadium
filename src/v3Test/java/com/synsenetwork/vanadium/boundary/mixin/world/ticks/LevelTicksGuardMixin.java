package com.synsenetwork.vanadium.boundary.mixin.world.ticks;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.world.ticks.LevelTicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The ticks of new terrain go to its own chunks, and never through the level's. */
@Mixin(LevelTicks.class)
public abstract class LevelTicksGuardMixin {
    @Inject(method = "schedule", at = @At("HEAD"))
    private void vanadium$guardSchedule(CallbackInfo ci) {
        WorkerBoundary.keepOut("LevelTicks.schedule");
    }
}
