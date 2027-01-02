package com.synsenetwork.vanadium.session;

import io.netty.channel.Channel;
import org.jspecify.annotations.Nullable;

/** A packet listener's {@link PlayLiveness}. */
public interface LivenessAccess {
    /** Null if vanilla looks after the connection: outside the play phase, for example. Any thread. */
    @Nullable PlayLiveness vanadium$liveness();

    /**
     * Directly before the connection gets this listener.
     *
     * @param channel the connection's own, which vanilla keeps private
     */
    void vanadium$startLiveness(Channel channel);
}
