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
 * Gives dust its power where a level's tick begins and ends, and between its scheduled ticks and the sending of its
 * changed blocks. At the beginning the game time is still that of the last tick, so a repeater behind dust that was
 * solved between two ticks is as late as in vanilla.
 */
@Mixin(ServerLevel.class)
public abstract class RedstoneTurnsMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void vanadium$beginRedstone(BooleanSupplier haveTime, CallbackInfo ci) {
        this.vanadium$pumpRedstone();
    }

    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;tick(Ljava/util/function/BooleanSupplier;Z)V"))
    private void vanadium$followScheduledTicks(BooleanSupplier haveTime, CallbackInfo ci) {
        this.vanadium$pumpRedstone();
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void vanadium$endRedstone(BooleanSupplier haveTime, CallbackInfo ci) {
        this.vanadium$pumpRedstone();
    }

    @Unique
    private void vanadium$pumpRedstone() {
        WorldSimulation simulation = WorldSimulation.of((ServerLevel) (Object) this);
        if (simulation != null) {
            simulation.redstone().pump();
        }
    }
}
