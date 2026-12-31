package com.synsenetwork.vanadium.tick

/**
 * Work that can wait, done by the server thread in small steps while it has nothing else to do between two ticks. Players'
 * packets and chunk tasks come first, and no step starts shortly before the next tick. A server without spare time still does
 * one slice per tick, so the work always ends.
 *
 * What a player waits for shares the time between ticks with the chunk tasks instead ([takeTurn]). For the server thread only.
 */
class SpareTime {
    fun interface Work {
        /** Does a small part of the work; false when none is left. */
        fun step(): Boolean
    }

    private val queue = ArrayDeque<Work>()
    private val urgent = ArrayDeque<Work>()
    private var used = false
    private var stopped = false

    /** How much more time than the chunk tasks the urgent work has had, in nanoseconds. */
    private var ahead = 0L

    /** True while vanilla's autosave runs: what it would save in one go is [add]ed here instead, piece by piece. */
    var autosaving = false

    fun add(work: Work) {
        if (!stopped) queue.addLast(work)
    }

    /** Adds [work] a player waits for: it goes before what was [add]ed. */
    fun addUrgent(work: Work) {
        if (!stopped) urgent.addLast(work)
    }

    /**
     * Drops what is left and whatever comes later. A stopping server saves everything itself, nobody travels or joins any
     * more, and a search that asked for its chunks again would keep it from stopping.
     */
    fun stop() {
        stopped = true
        queue.clear()
        urgent.clear()
    }

    fun isEmpty(): Boolean = urgent.isEmpty() && queue.isEmpty()

    /** Works for a slice when there is work and [nanosLeft], the time before the next tick, is enough; otherwise returns false. */
    fun use(nanosLeft: Long): Boolean {
        if (isEmpty() || nanosLeft < RESERVED_NANOS) return false
        runSlice()
        return true
    }

    /** Before the server runs a chunk task: does a slice of urgent work instead when that is due; otherwise returns false. */
    fun takeTurn(): Boolean {
        if (urgent.isEmpty() || ahead > 0) return false
        val start = System.nanoTime()
        runSlice()
        ahead += System.nanoTime() - start
        return true
    }

    /** A chunk task has taken [nanos]. */
    fun chunksWorked(nanos: Long) {
        ahead = if (urgent.isEmpty()) 0 else ahead - nanos
    }

    /** The server has stopped waiting for the next tick. */
    fun waitEnded() {
        if (!used) runSlice()
        used = false
    }

    private fun runSlice() {
        used = true
        val end = System.nanoTime() + SLICE_NANOS
        while (!isEmpty() && System.nanoTime() < end) {
            val works = if (urgent.isNotEmpty()) urgent else queue
            // Not in the queue while it runs: a step that fails must not run again, and one that waits not inside itself.
            val work = works.removeFirst()
            if (work.step()) works.addFirst(work)
        }
    }

    private companion object {
        /** Short, because a player's packet waits for the end of it. */
        const val SLICE_NANOS = 500_000L

        /** Longer than a slice and its last step, so that the next tick starts on time. */
        const val RESERVED_NANOS = 2_000_000L
    }
}
