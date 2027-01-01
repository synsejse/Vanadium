package com.synsenetwork.vanadium.boundary.mixin.network;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Workers offer output to the connection's session. Vanilla's way takes a monitor, and the end of one waits. */
@Mixin(Connection.class)
public abstract class ConnectionGuardMixin {
    @Inject(method = "send("
            + "Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V", at = @At("HEAD"))
    private void vanadium$guardSend(CallbackInfo ci) {
        WorkerBoundary.keepOut("Connection.send");
    }

    @Inject(method = "flushChannel", at = @At("HEAD"))
    private void vanadium$guardFlush(CallbackInfo ci) {
        WorkerBoundary.keepOut("Connection.flushChannel");
    }

    @Inject(method = "disconnect(Lnet/minecraft/network/DisconnectionDetails;)V", at = @At("HEAD"))
    private void vanadium$guardDisconnect(CallbackInfo ci) {
        WorkerBoundary.keepOut("Connection.disconnect");
    }
}
