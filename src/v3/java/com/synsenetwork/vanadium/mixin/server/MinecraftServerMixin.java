package com.synsenetwork.vanadium.mixin.server;

import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** The empty-server branch skips Fabric's tick events, so the clock needs its own pause here. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
    @Inject(method = "tickServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V"))
    private void vanadium$pauseWhenEmpty(BooleanSupplier haveTime, CallbackInfo ci) {
        VanadiumServer simulation = VanadiumServer.instance();
        if (simulation != null) {
            simulation.pauseWhenEmpty();
        }
    }
}
