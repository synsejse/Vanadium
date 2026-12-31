package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.network.FrameEncoder;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.MinecraftServer;

/** How frames for a server's players are encoded: the play protocol and the server's compression threshold. */
record PlayFrames(ProtocolInfo<?> protocol, int threshold) {

    static PlayFrames of(MinecraftServer server) {
        ProtocolInfo<?> protocol = GameProtocols.CLIENTBOUND_TEMPLATE
                .bind(RegistryFriendlyByteBuf.decorator(server.registryAccess()));
        return new PlayFrames(protocol, server.getCompressionThreshold());
    }

    /**
     * Appends {@code packet}'s frame to {@code out}; false when it cannot be sent as one ({@link FrameEncoder#encode}).
     */
    boolean encode(Packet<?> packet, ByteBuf out) {
        return FrameEncoder.get().encode(packet, this.protocol, this.threshold, out);
    }

    /** For packets that can always be sent as a frame. */
    void append(Packet<?> packet, ByteBuf out) {
        if (!this.encode(packet, out)) {
            throw new IllegalStateException("could not encode " + packet);
        }
    }
}
