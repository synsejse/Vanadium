package com.synsenetwork.vanadium.session;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.jspecify.annotations.Nullable;

/**
 * Takes a place in a {@link PacketOutput}, and becomes a packet that other connections get too, or nothing, when that
 * place is written. No transport ever sees the marker.
 */
public interface SharedMarker extends Packet<ClientGamePacketListener> {
    /** What to write in its place, or null for nothing. The event loop of the output's connection. */
    @Nullable SharedPacket<?> atWrite();

    @Override
    default void handle(ClientGamePacketListener listener) {
        throw new IllegalStateException("A marker was received as a packet");
    }
}
