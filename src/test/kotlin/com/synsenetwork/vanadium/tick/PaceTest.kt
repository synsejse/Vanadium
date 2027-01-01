package com.synsenetwork.vanadium.tick

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaceTest {
    @Test
    fun whatFitsFollowsTheLatestSpeed() {
        val pace = Pace(least = 100)
        repeat(20) { pace.ran(1_000, 5_000_000) }
        assertEquals(2_000, pace.fit(10_000_000))
        assertEquals(100, pace.fit(0), "some always run")
        assertEquals(Int.MAX_VALUE, pace.fit(Long.MAX_VALUE))
        // A few tasks with a wave's fixed cost say nothing about a thousand.
        pace.ran(10, 5_000_000)
        assertEquals(2_000, pace.fit(10_000_000))
        // Ten times slower: noticed at once.
        pace.ran(1_000, 50_000_000)
        assertTrue(pace.fit(10_000_000) < 500)
    }

    /** Offers [ran]'s tasks in a tick with [nanos], each taking 1 µs, and counts who ran; returns how many did. */
    private fun Turns.tick(ran: IntArray, nanos: Long): Int {
        begin(nanos)
        var count = 0
        for (i in ran.indices) if (next()) {
            ran[i]++
            count++
        }
        assertEquals(ran.size - count, waiting)
        end(count * 1_000L)
        return count
    }

    @Test
    fun tasksTakeTurns() {
        val turns = Turns(least = 100)
        val ran = IntArray(1_000)
        assertEquals(1_000, turns.tick(ran, Long.MAX_VALUE))
        repeat(20) { assertEquals(1_000, turns.tick(ran, 5_000_000), "all fit in") }
        // Room for 300: each task gets as many turns as the others, give or take one.
        ran.fill(0)
        repeat(100) { assertTrue(turns.tick(ran, 300_000) in 250..350) }
        assertTrue(ran.max() - ran.min() <= 1, "${ran.toList()}")
        assertTrue(ran.min() in 29..30, "${ran.min()}")
        // Hardly any time: some run all the same.
        assertTrue(turns.tick(ran, 0) > 50)
        ran.fill(0)
        repeat(3) { turns.tick(ran, Long.MAX_VALUE) }
        assertTrue(ran.all { it == 3 }, "with time again everything runs in every tick")
    }

    @Test
    fun turnsGoOnWhenTasksComeAndGo() {
        val turns = Turns(least = 100)
        val many = IntArray(2_000)
        val few = IntArray(300)
        turns.tick(many, Long.MAX_VALUE)
        repeat(20) { turns.tick(many, 200_000) }
        repeat(50) { tick ->
            // The first tick with fewer still expects many: fewer than fit run, but some do.
            val ran = turns.tick(few, 200_000)
            if (tick == 0) assertTrue(ran in 10..60, "$ran") else assertTrue(ran in 150..256, "tick $tick ran $ran")
        }
        assertTrue(few.max() - few.min() <= 1, "${few.toList()}")
    }

    @Test
    fun whoRunsOutOfTurnCountsAsRun() {
        val turns = Turns(least = 100)
        turns.tick(IntArray(1_000), Long.MAX_VALUE)
        repeat(20) { turns.tick(IntArray(1_000), 5_000_000) }
        // Room for 300, and 100 more run although it is not their turn.
        turns.begin(300_000)
        var waiting = 0
        repeat(1_000) { if (!turns.next()) waiting++ }
        repeat(100) { turns.added() }
        assertEquals(waiting - 100, turns.waiting)
        // Twice the time for all who ran: judged by its turn alone, a task would seem to have become even slower.
        turns.end((1_000 - waiting + 100) * 2_000L)
        assertTrue(turns.tick(IntArray(1_000), 300_000) in 180..220)
    }
}
