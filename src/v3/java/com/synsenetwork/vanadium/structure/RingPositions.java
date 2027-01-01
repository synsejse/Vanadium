package com.synsenetwork.vanadium.structure;

import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Whether Minecraft has found the places of the structures that lie in rings around the origin, the strongholds. It
 * searches the biomes around each of them in the background from the creation of a level on. Every new chunk needs the
 * result for its structures, so their step waits here, and no thread does. One per level. Any thread.
 */
public final class RingPositions {
    /** Done once every search has ended, also if one has failed. */
    private final CompletableFuture<Void> known;

    /** @param searches one for each placement in rings; none if the level has no such structures */
    public RingPositions(Collection<? extends CompletableFuture<?>> searches) {
        this.known = CompletableFuture.allOf(searches.toArray(CompletableFuture<?>[]::new));
    }

    /** Whether nobody who asks Minecraft for the positions has to wait any more. */
    public boolean areKnown() {
        return this.known.isDone();
    }

    /**
     * Runs a step that asks Minecraft for the positions: at once if they are known, and otherwise later.
     *
     * @param resume runs the step if it has to wait
     * @return what the step returns. It fails if the step throws later. A search that has failed doesn't keep the step
     *         from running, because Minecraft throws the failure when the step asks for the positions
     */
    public <T> CompletableFuture<T> whenKnown(Consumer<Runnable> resume, Supplier<CompletableFuture<T>> step) {
        if (this.known.isDone()) {
            return step.get();
        }

        // Attach the step first. Even a search that finishes during registration runs it on the chunk's dispatcher.
        CompletableFuture<Void> dispatched = new CompletableFuture<>();
        CompletableFuture<T> result = dispatched.thenCompose(_ -> step.get());
        this.known.whenComplete((_, _) -> {
            try {
                resume.accept(() -> dispatched.complete(null));
            } catch (Throwable failure) {
                dispatched.completeExceptionally(failure);
            }
        });
        return result;
    }
}
