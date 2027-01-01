package com.synsenetwork.vanadium.playerfile;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One connection that prepares to join. From {@link PlayerFiles#openLogin} until it is closed, what is in the player's
 * files stays in memory, and every save meanwhile replaces it. Any thread.
 */
public final class PlayerLogin implements AutoCloseable {
    private final PlayerFiles files;
    private final UUID player;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean ready;

    PlayerLogin(PlayerFiles files, UUID player) {
        this.files = files;
        this.player = player;
    }

    /** Whether the files have been read, so that the server thread can have them without waiting. */
    public boolean isReady() {
        return this.ready;
    }

    void setReady() {
        this.ready = true;
    }

    boolean isClosed() {
        return this.closed.get();
    }

    /** Once the player has joined or has given up. Calling it again does nothing. */
    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            this.files.release(this.player);
        }
    }
}
