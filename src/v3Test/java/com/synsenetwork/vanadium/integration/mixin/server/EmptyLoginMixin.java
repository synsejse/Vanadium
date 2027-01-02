package com.synsenetwork.vanadium.integration.mixin.server;

import com.synsenetwork.vanadium.integration.EmptyLoginChecks;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/**
 * An empty server that pauses skips Fabric's tick events, so {@code EmptyLoginChecks} gets one of its own here. Vanilla
 * only calls this method directly from {@code tickServer} in that branch.
 */
@Mixin(MinecraftServer.class)
public abstract class EmptyLoginMixin {
    @Inject(method = "tickServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V", shift = At.Shift.AFTER))
    private void vanadium$afterPausedTick(BooleanSupplier haveTime, CallbackInfo ci) {
        EmptyLoginChecks.PAUSED_TICK.invoker().onEndTick((MinecraftServer) (Object) this);
    }
}
