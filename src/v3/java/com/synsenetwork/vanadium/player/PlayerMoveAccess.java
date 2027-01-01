package com.synsenetwork.vanadium.player;

import org.jspecify.annotations.Nullable;

/** What a movement packet carries from the event loop to the server thread, whose packet queue hands it over safely. */
public interface PlayerMoveAccess {
    /** Null if the packet didn't arrive through a session with {@link PlayerMovement}. */
    @Nullable PlayerMove vanadium$move();

    void vanadium$setMove(PlayerMove move);
}
