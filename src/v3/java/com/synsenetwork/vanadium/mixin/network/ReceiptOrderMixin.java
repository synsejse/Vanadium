package com.synsenetwork.vanadium.mixin.network;

import com.synsenetwork.vanadium.action.PredictedActions;
import com.synsenetwork.vanadium.action.PredictedActionsAccess;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Skips a queued packet that {@link PredictedActions} has handled before its tick. */
@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
public abstract class ReceiptOrderMixin {
    @Shadow
    @Final
    private PacketListener listener;

    @Shadow
    @Final
    private Packet<?> packet;

    @Inject(method = "handle", at = @At("HEAD"), cancellable = true)
    private void vanadium$skipHandled(CallbackInfo ci) {
        if (this.listener instanceof PredictedActionsAccess access) {
            PredictedActions actions = access.vanadium$actions();
            if (actions != null && !actions.begin(this.packet)) {
                ci.cancel();
            }
        }
    }
}
