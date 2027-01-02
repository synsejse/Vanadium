package com.synsenetwork.vanadium.integration;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.time.Duration;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Says from {@link #begin} to {@link #release} that the entities of one chunk are not loaded yet. They are loaded as
 * usual, only {@link ServerLevel#areEntitiesLoaded} denies it. A server thread that would wait for them gets an
 * exception instead, which costs the login its connection and doesn't hang the run. After {@link #failRead} a login is
 * told that they can't be read either. The level and its saves never hear of that. Server thread.
 */
public final class HeldLoginEntities {
    /** More than the steps take that run meanwhile, and less than the 60 s after which the fixture's watchdog acts. */
    private static final Duration MAX_HOLD = Duration.ofSeconds(45);

    /** Static, because the mixin asks it and a live process has only one server. Null while nothing is held. */
    private static volatile @Nullable HeldLoginEntities current;

    private final ServerLevel level;
    private final ChunkPos chunk;

    /** Whether somebody was told that the entities are missing although they are there. */
    private boolean hasRefused;

    /** When that happened first. */
    private long refusedNanos;

    /** Whether a login that asks is told that the entities can't be read. */
    private boolean isUnreadable;

    /** Why the hold went wrong, also if vanilla has caught it. */
    private @Nullable IllegalStateException failure;

    HeldLoginEntities(ServerLevel level, ChunkPos chunk) {
        this.level = level;
        this.chunk = chunk;
    }

    void begin() {
        check(current == null, "the entities of another chunk are held");
        current = this;
    }

    /** From here to the release, reading the entities has failed for whoever joins. */
    void failRead() {
        this.isUnreadable = true;
    }

    /** A second call does nothing. */
    void release() {
        if (current == this) {
            current = null;
        }
    }

    boolean hasRefused() {
        return this.hasRefused;
    }

    /** Fails if the hold is over, or the server thread would have waited for its end. */
    void checkHeld() {
        if (this.failure != null) {
            throw new AssertionError("the login did not wait by itself", this.failure);
        }
        check(current == this, "the entities are no longer held");
    }

    /** Whether to deny that the entities of this chunk, which are there, are loaded. */
    public static boolean refuses(ServerLevel level, long chunk) {
        HeldLoginEntities held = current;
        if (held == null || held.level != level || held.chunk.pack() != chunk) {
            return false;
        }

        long now = System.nanoTime();
        if (!held.hasRefused) {
            held.hasRefused = true;
            held.refusedNanos = now;
        }
        // Also ends a wait that doesn't go through the level's own method.
        if (now - held.refusedNanos > MAX_HOLD.toNanos()) {
            throw held.fail("the held entities were not released within " + MAX_HOLD.toSeconds() + " s");
        }
        return true;
    }

    /** Whether to tell a login that the entities of this chunk can't be read. */
    public static boolean failsRead(ServerLevel level, long chunk) {
        HeldLoginEntities held = current;
        return held != null && held.isUnreadable && held.level == level && held.chunk.pack() == chunk;
    }

    /** Before the server thread waits for the entities in this square. */
    public static void guardWait(ServerLevel level, ChunkPos center, int radius) {
        HeldLoginEntities held = current;
        if (held != null && held.level == level && held.chunk.getChessboardDistance(center) <= radius) {
            throw held.fail("the server thread would wait for the entities around the chunk " + center);
        }
    }

    private IllegalStateException fail(String reason) {
        IllegalStateException failure = new IllegalStateException(reason);
        if (this.failure == null) {
            this.failure = failure;
        }
        return failure;
    }
}
