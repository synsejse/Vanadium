package com.synsenetwork.vanadium.mixin.server;

import com.synsenetwork.vanadium.action.ReadyActions;
import com.synsenetwork.vanadium.action.ReadyActionsAccess;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Has the server's {@link ReadyActions} run while the server thread waits for the next tick. Vanilla's own tasks wait
 * for up to three ticks on a server that is behind, and packets always wait for the next one.
 */
@Mixin(MinecraftServer.class)
public abstract class ReceiptHostMixin implements ReadyActionsAccess {
    @Shadow
    @Final
    private Thread serverThread;

    @Unique
    private ReadyActions vanadium$readyActions;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createReadyActions(CallbackInfo ci) {
        this.vanadium$readyActions = new ReadyActions(this.serverThread);
    }

    @Override
    public ReadyActions vanadium$readyActions() {
        return this.vanadium$readyActions;
    }

    /** Between two tasks, and once at least before each tick. */
    @Inject(method = "pollTask", at = @At("HEAD"))
    private void vanadium$runReadyActions(CallbackInfoReturnable<Boolean> cir) {
        this.vanadium$readyActions.runNext();
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void vanadium$closeReadyActions(CallbackInfo ci) {
        this.vanadium$readyActions.close();
    }
}
