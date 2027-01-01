package com.synsenetwork.vanadium.session;

import net.minecraft.network.ProtocolInfo;
import org.jspecify.annotations.Nullable;

/** What a {@link FrameBatch} needs of the connection whose encoder it goes past. */
public interface MotionOutputAccess {
    /** The protocol that the connection's encoder was last set up for, or null before the first. Any thread. */
    @Nullable ProtocolInfo<?> vanadium$outboundProtocol();

    /** Adds a packet that vanilla did not see to what it counts as sent. Any thread. */
    void vanadium$countFrame();
}
