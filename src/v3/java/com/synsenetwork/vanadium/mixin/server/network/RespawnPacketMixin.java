package com.synsenetwork.vanadium.mixin.server.network;

import com.synsenetwork.vanadium.action.PredictedActionsAccess;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tells of each respawn packet, whoever sends it. With another level the client counts its predictions from the start,
 * and two such changes in one tick can leave the player in the level they were in.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class RespawnPacketMixin {
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V",
            at = @At("HEAD"))
    private void vanadium$beforeRespawn(Packet<?> packet, @Nullable ChannelFutureListener listener, CallbackInfo ci) {
        if (packet instanceof ClientboundRespawnPacket respawn && this instanceof PredictedActionsAccess access) {
            access.vanadium$beforeRespawn(respawn);
        }
    }
}
