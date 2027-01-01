package com.synsenetwork.vanadium.session;

import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

/**
 * What {@link ConnectionTransport} and {@link PacketStream} need of a connection in the play phase without waiting for
 * the server thread, which vanilla's own methods can do. The connection's event loop.
 */
public interface ConnectionAccess {
    /** The output of this play phase, or null outside it. Any thread. */
    @Nullable PacketOutput vanadium$output();

    /** Writes a packet that did not come from vanilla as vanilla does once its turn has come, and does not flush. */
    void vanadium$write(Packet<?> packet);

    /** As {@link #vanadium$write}, for a packet that vanilla has counted as sent. */
    void vanadium$writeSent(Packet<?> packet, @Nullable ChannelFutureListener listener);

    /** Why the connection ends, for the server thread to read once the channel is closed. Set before closing it. */
    void vanadium$setDisconnectionDetails(DisconnectionDetails details);
}
