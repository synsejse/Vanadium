package com.synsenetwork.vanadium.save;

import java.util.concurrent.CompletableFuture;

/**
 * One kind of data that a {@link WorldFlush} brings to the disk. It copies what belongs to the live world on the server
 * thread, and others write the copies. Nothing here waits. What a method throws fails this part only. Server thread.
 */
interface FlushPart {
    /** For admins, as in "waits for". */
    String name();

    /** Copies all that can be copied at once. Called for all parts in one go, so these copies fit together. */
    void begin();

    /**
     * Copies what {@link #begin} could not, because something else still needed it. Each call gets further, also if the
     * time is up already.
     *
     * @param deadlineNanos of {@link System#nanoTime}, when the rest is for the next call
     * @return whether everything is copied
     */
    default boolean copyRest(long deadlineNanos) {
        return true;
    }

    /**
     * Called once, after everything is copied.
     *
     * @return done once the device has all copies, and everything older that was still on its way. Fails if it hasn't
     */
    CompletableFuture<?> finishWrites();
}
