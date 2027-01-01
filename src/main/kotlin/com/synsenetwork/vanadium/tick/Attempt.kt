package com.synsenetwork.vanadium.tick

import java.util.concurrent.CompletableFuture
import java.util.function.Consumer
import java.util.function.Supplier

/**
 * Work that does not wait for a chunk: the tick of a player, a mob or a block, a block's update, the search for the place where
 * somebody arrives. At the first chunk that is not there it ends ([NotThere]). The chunk loads in the background, and the work
 * starts over once it has come, or with the next tick. What it did before it ended stays done.
 *
 * Vanilla loads the chunk on the spot, and the whole server waits for it. Its ticks hardly ever read further than what is loaded
 * around them: a phantom circles a place whose player has left, a bee's hive is far away, a redstone line runs over the edge.
 * Those of mods may.
 */
object Attempt {
    private class State {
        var running = false
        var inFrame = false
        var missing: NotThere? = null
    }

    private val states = ThreadLocal.withInitial(::State)

    /** Whether what this thread does ends at a missing chunk. */
    @JvmStatic
    fun isRunning(): Boolean = states.get().running

    /** Runs [work] for [item]. Returns null when it has finished, or what was missing. */
    @JvmStatic
    fun <T> run(work: Consumer<T>, item: T): NotThere? {
        val state = states.get()
        val outerRunning = state.running
        val outerMissing = state.missing
        state.running = true
        state.missing = null
        try {
            work.accept(item)
            return state.missing
        } catch (failure: Exception) {
            // It may have caught what ended it, and failed because it went on.
            return state.missing ?: throw failure
        } finally {
            state.running = outerRunning
            state.missing = outerMissing
        }
    }

    /** Runs [tick] for [item]. When it ends early, which returns false, what it lacks is loaded for a later tick. */
    @JvmStatic
    fun <T> tick(tick: Consumer<T>, item: T): Boolean {
        val missing = run(tick, item) ?: return true
        WorkerPool.runAfterParallelWave { missing.request.get() }
        return false
    }

    /** What to throw to end the running attempt; it ends even if somebody catches that. [NotThere.request] is [request]. */
    @JvmStatic
    fun end(request: Supplier<out CompletableFuture<*>>): NotThere {
        val missing = NotThere(request)
        states.get().missing = missing
        return missing
    }

    /** The running attempt is about to change something and must not start over: from here on it waits as vanilla does. */
    @JvmStatic
    fun commit() {
        val state = states.get()
        val missing = state.missing
        if (missing != null) throw missing
        state.running = false
    }

    /** Runs [work], which waits for chunks as vanilla does although an attempt or a frame has led to it. */
    @JvmStatic
    fun waiting(work: Runnable) {
        val state = states.get()
        val running = state.running
        val inFrame = state.inFrame
        state.running = false
        state.inFrame = false
        try {
            work.run()
        } finally {
            state.running = running
            state.inFrame = inFrame
        }
    }

    /**
     * Whether this thread runs a frame. Whoever asks then whether a chunk is loaded hears that one on its way is not: a raid looks
     * for a place 100 blocks away, and would read its blocks next.
     */
    fun isInFrame(): Boolean = states.get().inFrame

    fun inFrame(work: Runnable) {
        val state = states.get()
        state.inFrame = true
        try {
            work.run()
        } finally {
            state.inFrame = false
        }
    }
}

/**
 * Ends an [Attempt]: something it needs is not there. [request], to be called on the server thread outside waves, asks for it and
 * completes once it has come.
 */
class NotThere(val request: Supplier<out CompletableFuture<*>>) : RuntimeException(null, null, false, false)
