package com.synsenetwork.vanadium.tracking;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.GamePacketTypes;
import org.jspecify.annotations.Nullable;

/**
 * Takes a place among the packets that vanilla sends to a connection, and becomes a packet or nothing when that place
 * is written. So what is sent is decided on the event loop, in order with everything that vanilla sends. No encoder
 * ever sees a marker: {@link ObserverSession#atWrite} replaces it.
 */
public sealed interface StreamMarker extends Packet<ClientGamePacketListener> permits Pairing.Opening {
    /** What to write in its place, or null for nothing. The event loop of the session's connection. */
    @Nullable Packet<?> atWrite(ObserverSession session);

    /** What it may become. */
    @Override
    default PacketType<? extends Packet<ClientGamePacketListener>> type() {
        return GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC;
    }

    @Override
    default void handle(ClientGamePacketListener listener) {
        throw new IllegalStateException("A marker was received as a packet");
    }
}
