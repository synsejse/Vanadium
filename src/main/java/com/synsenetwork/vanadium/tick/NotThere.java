package com.synsenetwork.vanadium.tick;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Ends an {@link Attempt}: something it needs is not there. */
public final class NotThere extends RuntimeException {
    private final Supplier<? extends CompletableFuture<?>> request;

    NotThere(Supplier<? extends CompletableFuture<?>> request) {
        super(null, null, false, false);
        this.request = request;
    }

    /**
     * Asks for what is missing and completes once it has come; to be called on the server thread, outside waves.
     */
    public Supplier<? extends CompletableFuture<?>> request() {
        return this.request;
    }
}
