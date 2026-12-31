package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Work that does not wait for a chunk: the tick of a player, a mob or a block, a block's update, the search for the
 * place where somebody arrives. At the first chunk that is not there it ends ({@link NotLoadedException}). The chunk
 * loads in the background, and the work starts over once it has come, or with the next tick. What it did before it
 * ended stays done.
 *
 * <p>Vanilla loads the chunk on the spot, and the whole server waits for it. Its ticks hardly ever read further than
 * what is loaded around them: a phantom circles a place whose player has left, a bee's hive is far away, a redstone
 * line runs over the edge. Those of mods may.
 */
public final class TickAttempt {
    private static final ThreadLocal<State> STATES = ThreadLocal.withInitial(State::new);

    /** Where one thread stands. */
    private static final class State {
        private boolean running;
        private boolean inFrame;

        /** What the running attempt lacked, or null. */
        private @Nullable NotLoadedException missing;
    }

    private TickAttempt() {
    }

    /** Whether what this thread does ends at a missing chunk. */
    public static boolean isRunning() {
        return STATES.get().running;
    }

    /** Runs {@code work} for {@code item}. Returns null when it has finished, or what was missing. */
    public static <T> @Nullable NotLoadedException run(Consumer<T> work, T item) {
        State state = STATES.get();
        boolean outerRunning = state.running;
        NotLoadedException outerMissing = state.missing;
        state.running = true;
        state.missing = null;
        try {
            work.accept(item);
            return state.missing;
        } catch (Exception failure) {
            // It may have caught what ended it, and failed because it went on.
            if (state.missing == null) {
                throw failure;
            }
            return state.missing;
        } finally {
            state.running = outerRunning;
            state.missing = outerMissing;
        }
    }

    /**
     * Runs {@code tick} for {@code item}. When it ends early, which returns false, what it lacks is loaded for a later
     * tick.
     */
    public static <T> boolean tick(Consumer<T> tick, T item) {
        NotLoadedException missing = run(tick, item);
        if (missing == null) {
            return true;
        }

        CurrentWave.runAfterParallelWave(() -> missing.request().get());
        return false;
    }

    /**
     * What to throw to end the running attempt; it ends even if somebody catches that. {@code request} asks for what is
     * missing ({@link NotLoadedException#request}).
     */
    public static NotLoadedException end(Supplier<? extends CompletableFuture<?>> request) {
        NotLoadedException missing = new NotLoadedException(request);
        STATES.get().missing = missing;
        return missing;
    }

    /**
     * The running attempt is about to change something and must not start over: from here on it waits as vanilla does.
     */
    public static void commit() {
        State state = STATES.get();
        if (state.missing != null) {
            throw state.missing;
        }

        state.running = false;
    }

    /** Runs {@code work}, which waits for chunks as vanilla does although an attempt or a frame has led to it. */
    public static void waiting(Runnable work) {
        State state = STATES.get();
        boolean running = state.running;
        boolean inFrame = state.inFrame;
        state.running = false;
        state.inFrame = false;
        try {
            work.run();
        } finally {
            state.running = running;
            state.inFrame = inFrame;
        }
    }

    /**
     * Whether this thread runs a frame. Whoever asks then whether a chunk is loaded hears that one on its way is not: a
     * raid looks for a place 100 blocks away, and would read its blocks next.
     */
    public static boolean isInFrame() {
        return STATES.get().inFrame;
    }

    /** Runs a frame's {@code work}. */
    public static void inFrame(Runnable work) {
        State state = STATES.get();
        state.inFrame = true;
        try {
            work.run();
        } finally {
            state.inFrame = false;
        }
    }
}
