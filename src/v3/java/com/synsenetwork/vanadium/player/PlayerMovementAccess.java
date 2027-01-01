package com.synsenetwork.vanadium.player;

import org.jspecify.annotations.Nullable;

/** The {@link PlayerMovement} of a player's connection. Any thread. */
public interface PlayerMovementAccess {
    /** Null before the connection's first tick with a simulated level. It stays after the player has left. */
    @Nullable PlayerMovement vanadium$movement();
}
