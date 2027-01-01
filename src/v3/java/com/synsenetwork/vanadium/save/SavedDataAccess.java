package com.synsenetwork.vanadium.save;

import java.util.concurrent.CompletableFuture;

/** What a {@code SavedDataStorage} knows of its files. Server thread. */
public interface SavedDataAccess {
    /**
     * Copies what has changed, and what could not be written before, and has it written.
     *
     * @return done once everything up to here is on the disk. Fails if something isn't
     */
    CompletableFuture<Void> vanadium$startFlush();
}
