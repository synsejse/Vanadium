package com.synsenetwork.vanadium.mixin.world.ticks;

import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.fluid.FluidTicksAccess;
import com.synsenetwork.vanadium.fluid.FluidTurns;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Whoever clears or copies the scheduled ticks of an area means the flows that wait for a turn, too. Vanilla has run
 * those by then, and can't find them in its queue any more.
 */
@Mixin(LevelTicks.class)
public abstract class FluidTicksMixin<T> implements FluidTicksAccess {
    @Unique
    private @Nullable FluidTurns vanadium$flows;

    @Override
    public @Nullable FluidTurns vanadium$flows() {
        return this.vanadium$flows;
    }

    @Override
    public void vanadium$setFlows(@Nullable FluidTurns flows) {
        this.vanadium$flows = flows;
    }

    @Inject(method = "clearArea", at = @At("HEAD"))
    private void vanadium$clearFlows(BoundingBox area, CallbackInfo ci) {
        if (this.vanadium$flows != null) {
            this.vanadium$flows.clear(area);
        }
    }

    /** Before vanilla schedules the first copy: the area may overlap the one that it is copied to. */
    @Inject(method = "copyAreaFrom", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/world/ticks/LevelTicks;forContainersInArea("
                    + "Lnet/minecraft/world/level/levelgen/structure/BoundingBox;"
                    + "Lnet/minecraft/world/ticks/LevelTicks$PosAndContainerConsumer;)V"))
    private void vanadium$copyFlows(LevelTicks<T> source, BoundingBox area, Vec3i offset, CallbackInfo ci,
                                    @Local List<ScheduledTick<Fluid>> ticksToAdd) {
        FluidTurns flows = ((FluidTicksAccess) source).vanadium$flows();
        if (flows != null) {
            flows.copyFlows(area, ticksToAdd);
        }
    }
}
