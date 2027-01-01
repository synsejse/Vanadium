package com.synsenetwork.vanadium.network;

/** On the connection of a client that has not joined yet. */
public interface JoiningConnectionAccess {
    /**
     * Spawns the player with {@code join} in spare time, once the entities around the place are loaded. Server thread
     * only.
     */
    void vanadium$joinWhenReady(Runnable join);
}
