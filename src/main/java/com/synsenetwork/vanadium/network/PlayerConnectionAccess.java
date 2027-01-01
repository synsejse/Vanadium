package com.synsenetwork.vanadium.network;

/** Implemented by {@code ServerGamePacketListenerImpl}; see {@code ServerGamePacketListenerImplMixin}. */
public interface PlayerConnectionAccess {
    /** Ticks the player on the thread that owns it, unless the connection list does not tick it. */
    void vanadium$tickInWave();

    HeldInput vanadium$heldInput();

    /** Measures the player's next moves from here, as their tick does. */
    void vanadium$startMoving();
}
