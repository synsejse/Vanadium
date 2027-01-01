package com.synsenetwork.vanadium.session;

import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.Packet;

/**
 * What {@link ConnectionTransport} needs of a connection in the play phase without waiting for the server thread, which
 * vanilla's own methods can do. The connection's event loop.
 */
public interface ConnectionAccess {
    /** Writes the packet as vanilla does once its turn has come, and does not flush. */
    void vanadium$write(Packet<?> packet);

    /** Why the connection ends, for the server thread to read once the channel is closed. Set before closing it. */
    void vanadium$setDisconnectionDetails(DisconnectionDetails details);
}
