package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Sending packets and leaving the game from a worker. */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class ServerCommonPacketListenerImplMixin {
    /**
     * A tick's packets are flushed together at its end, but vanilla counts only those the server thread sends. Waves
     * run only inside the tick, so the workers' belong to it too.
     */
    @Redirect(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;isSameThread()Z"))
    private boolean vanadium$workersAreInFlushWindow(MinecraftServer server) {
        if (Vanadium.config().enabled && CurrentWave.isWorkerThread()) {
            return true;
        }
        return server.isSameThread();
    }

    /**
     * Vanilla makes any other thread wait here until the server thread has taken the player out of the game. A worker
     * would wait for its own wave to end, and a network thread for the tick, with the players of all its connections.
     * During a wave nobody leaves: its tasks go through the lists of players.
     */
    @WrapOperation(method = "disconnect(Lnet/minecraft/network/DisconnectionDetails;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;executeBlocking(Ljava/lang/Runnable;)V"))
    private void vanadium$leaveWithoutWaiting(MinecraftServer server, Runnable leave, Operation<Void> original) {
        if (server.isSameThread() || CurrentWave.isWorkerThread()) {
            CurrentWave.runAfterParallelWave(() -> original.call(server, leave));
        } else {
            server.execute(leave);
        }
    }
}
