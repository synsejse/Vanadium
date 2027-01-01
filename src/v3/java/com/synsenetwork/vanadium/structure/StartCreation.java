package com.synsenetwork.vanadium.structure;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * The structure starts of one new chunk, which a worker creates while the dispatcher goes on with other chunks. What
 * Minecraft does after them runs on the dispatcher again. The chunk belongs to the worker until then: no other step
 * sees it before its own is over, and its save waits for the whole generation. Used by the thread that begins it.
 */
public final class StartCreation {
    private final ChunkDispatcher dispatcher;

    /** All that has been asked for so far. */
    private CompletableFuture<Void> done;

    private StartCreation(ChunkDispatcher dispatcher, CompletableFuture<Void> done) {
        this.dispatcher = dispatcher;
        this.done = done;
    }

    /**
     * @param creation   fills the chunk, and uses nothing else that changes
     * @param workers    create the starts. Never the dispatcher, which has other chunks to go on with
     * @param dispatcher where the chunk's step belongs
     */
    public static StartCreation begin(Runnable creation, Executor workers, ChunkDispatcher dispatcher) {
        return new StartCreation(dispatcher, CompletableFuture.runAsync(creation, workers));
    }

    /** Runs it on the dispatcher after all before it, or never if one of these has failed. */
    public void then(Runnable action) {
        // Attached first, so that the action runs where this is completed: on the dispatcher, and nowhere else.
        CompletableFuture<Void> dispatched = new CompletableFuture<>();
        CompletableFuture<Void> ended = dispatched.thenRun(action);
        this.done.whenComplete((_, failure) -> {
            if (failure != null) {
                dispatched.completeExceptionally(failure);
                return;
            }
            try {
                this.dispatcher.dispatch(() -> dispatched.complete(null));
            } catch (Throwable refusal) {
                dispatched.completeExceptionally(refusal);
            }
        });
        this.done = ended;
    }

    /** The step's result, once all of it is over. It fails if a part of it did. */
    public <T> CompletableFuture<T> finish(CompletableFuture<T> result) {
        return this.done.thenCompose(_ -> result);
    }
}
