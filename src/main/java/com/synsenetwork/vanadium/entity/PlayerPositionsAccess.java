package com.synsenetwork.vanadium.entity;

import org.jspecify.annotations.Nullable;

/** A server level's {@link PlayerPositions}, while it has them. The server thread sets them between waves. */
public interface PlayerPositionsAccess {
    @Nullable PlayerPositions vanadium$playerPositions();

    void vanadium$setPlayerPositions(@Nullable PlayerPositions positions);
}
