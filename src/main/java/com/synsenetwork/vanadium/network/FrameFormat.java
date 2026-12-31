package com.synsenetwork.vanadium.network;

import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.MinecraftServer;

/**
 * How {@link FrameEncoder} makes a connection's frames: in which protocol, and with which compression threshold. Below
 * 0, frames carry no compression field; a packet of at least that many bytes is deflated.
 */
public record FrameFormat(ProtocolInfo<?> protocol, int threshold) {
    /** For the players of {@code server}. */
    public static FrameFormat ofPlayers(MinecraftServer server) {
        ProtocolInfo<?> protocol = GameProtocols.CLIENTBOUND_TEMPLATE
                .bind(RegistryFriendlyByteBuf.decorator(server.registryAccess()));
        return new FrameFormat(protocol, server.getCompressionThreshold());
    }
}
