package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/**
 * Lets water and lava flow where vanilla does: around the level's fluid ticks, and once more at the end of its tick.
 * Turns have the time of the entities for the flows that came due, so most are as early as in vanilla. Vanilla only
 * gets to its fluid ticks while the game isn't frozen.
 */
@Mixin(ServerLevel.class)
public abstract class FluidTurnsMixin {
    @Inject(method = "tick", at = @At(value = "INVOKE", ordinal = 1,
            target = "Lnet/minecraft/world/ticks/LevelTicks;tick(JILjava/util/function/BiConsumer;)V"))
    private void vanadium$beginFluids(BooleanSupplier haveTime, CallbackInfo ci) {
        this.vanadium$pumpFluids();
    }

    @Inject(method = "tick", at = @At(value = "INVOKE", ordinal = 1, shift = At.Shift.AFTER,
            target = "Lnet/minecraft/world/ticks/LevelTicks;tick(JILjava/util/function/BiConsumer;)V"))
    private void vanadium$followFluidTicks(BooleanSupplier haveTime, CallbackInfo ci) {
        this.vanadium$pumpFluids();
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void vanadium$endFluids(BooleanSupplier haveTime, CallbackInfo ci) {
        if (((ServerLevel) (Object) this).tickRateManager().runsNormally()) {
            this.vanadium$pumpFluids();
        }
    }

    @Unique
    private void vanadium$pumpFluids() {
        WorldSimulation simulation = WorldSimulation.of((ServerLevel) (Object) this);
        if (simulation != null) {
            simulation.fluids().pump();
        }
    }
}
