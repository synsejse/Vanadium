package com.synsenetwork.vanadium.tick

/**
 * How many of a stage's tasks fit into the time it has, judging by how fast they ran lately. Server thread only.
 *
 * @param least tasks that always fit; waves of fewer teach nothing, since their fixed cost would pass for slow tasks
 */
class Pace(private val least: Int) {
    /** Wall time per task with all threads at work. */
    private var nanosPerTask = FIRST_GUESS_NANOS

    fun fit(nanos: Long): Int {
        if (nanos == Long.MAX_VALUE) return Int.MAX_VALUE
        return (nanos / nanosPerTask).toInt().coerceAtLeast(least)
    }

    fun ran(tasks: Int, nanos: Long) {
        if (tasks < least) return
        nanosPerTask += (nanos.toDouble() / tasks - nanosPerTask) * SMOOTHING
    }

    private companion object {
        const val FIRST_GUESS_NANOS = 2_000.0

        /** High: a flood's tasks differ from the few that ran before it, and only the first waves are misjudged. */
        const val SMOOTHING = 0.5
    }
}

/**
 * Which of a stage's tasks run when not all fit into its time ([Pace]). The tasks sit on [PLACES] places, the first on
 * the first and so on, round and round; the turn passes over the places from tick to tick. So each task runs as often
 * as the others, also when a few come or go, and those of one tick are spread over all of them.
 */
class Turns(least: Int) {
    private val pace = Pace(least)

    /** Where the turn has got to. */
    private var position = 0.0

    /** This tick's places: [count] of them from [first]. */
    private var first = 0
    private var count = PLACES
    private var offered = 0
    private var ran = 0

    /** Starts a tick in which the stage has [nanos], [Long.MAX_VALUE] for as long as it takes. */
    fun begin(nanos: Long) {
        val room = pace.fit(nanos)
        // As many tasks as in the last tick, it expects.
        if (room >= offered) {
            count = PLACES
        } else {
            first = position.toInt()
            position += PLACES * room.toDouble() / offered
            count = position.toInt() - first
            if (position >= PLACES) position -= PLACES
        }
        offered = 0
        ran = 0
    }

    /**
     * Whether the next task, offered in the same order in every tick, runs in this one. One that runs although it was not
     * its turn is [added].
     */
    fun next(): Boolean {
        val place = offered++ % PLACES
        if (Math.floorMod(place - first, PLACES) >= count) return false
        ran++
        return true
    }

    fun added() {
        ran++
    }

    /** The tasks that ran took [nanos]. */
    fun end(nanos: Long) = pace.ran(ran, nanos)

    /** Tasks of the running tick that wait. */
    val waiting: Int get() = offered - ran

    private companion object {
        /** Few, so that a tick's tasks are close to its share of them even when there are only some hundred. */
        const val PLACES = 128
    }
}
