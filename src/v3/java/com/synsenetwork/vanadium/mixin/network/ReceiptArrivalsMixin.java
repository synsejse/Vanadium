package com.synsenetwork.vanadium.mixin.network;

import com.synsenetwork.vanadium.action.PredictedActions;
import com.synsenetwork.vanadium.action.PredictedActionsAccess;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tells a connection's {@link PredictedActions} of each packet before vanilla queues it for the next tick. */
@Mixin(PacketProcessor.class)
public abstract class ReceiptArrivalsMixin {
    /** Behind the check for a server that stops. */
    @Inject(method = "scheduleIfPossible", at = @At(value = "INVOKE",
            target = "Ljava/util/Queue;add(Ljava/lang/Object;)Z"))
    private void vanadium$noteArrival(PacketListener listener, Packet<?> packet, CallbackInfo ci) {
        if (listener instanceof PredictedActionsAccess access) {
            PredictedActions actions = access.vanadium$actions();
            if (actions != null) {
                actions.arrive(packet);
            }
        }
    }
}
