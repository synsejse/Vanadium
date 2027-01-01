package com.synsenetwork.vanadium.save;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * One request of a management client, whose response can wait for the end of a save. The save is started several of
 * Minecraft's calls further down, on the server thread, and finds the request in {@link #current}. The connection's
 * event loop waits for that start before it reads the result.
 */
public final class SaveCall {
    private static final ScopedValue<SaveCall> CURRENT = ScopedValue.newInstance();

    /** Null if the request has started no save, such as one with wrong parameters. */
    private @Nullable CompletableFuture<Boolean> saved;

    /** The request that this thread is running, or null if nobody can wait for a save without holding the thread. */
    public static @Nullable SaveCall current() {
        return CURRENT.isBound() ? CURRENT.get() : null;
    }

    public <T> T run(Supplier<T> method) {
        return ScopedValue.where(CURRENT, this).call(method::get);
    }

    /** @param saved as {@link WorldSaves#request} returns it */
    public void answerWith(CompletableFuture<Boolean> saved) {
        this.saved = saved;
    }

    @Nullable CompletableFuture<Boolean> saved() {
        return this.saved;
    }
}
