package com.synsenetwork.vanadium.action;

import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.jspecify.annotations.Nullable;

/** A play connection's {@link PredictedActions}, which its packet listener holds. */
public interface PredictedActionsAccess {
    /** Null if the connection has no output of ours. Then vanilla acknowledges by itself. Any thread. */
    @Nullable PredictedActions vanadium$actions();

    /** Directly before the packet is sent. Server thread. */
    void vanadium$beforeRespawn(ClientboundRespawnPacket packet);
}
