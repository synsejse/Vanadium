package com.synsenetwork.vanadium.tick

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerSpinTest {
    private val window = 5_000_000L
    private val due = 1_000_000_000L
    private val serverSpin = ServerSpin()

    @Test
    fun spinsOnlyInTheWindowBeforeTheArmedTick() {
        serverSpin.arm(due, window)
        // Far from the tick: park, but only until the window opens.
        assertFalse(serverSpin.spin(due, due - window - 1))
        assertEquals(30_000_000L - window, serverSpin.parkNanos(due, 30_000_000L))
        assertEquals(0L, serverSpin.parkNanos(due, window - 1))
        // Inside the window: one short slice per call, then back to the task loop.
        val start = System.nanoTime()
        assertTrue(serverSpin.spin(due, due - 10_000L))
        assertTrue(System.nanoTime() - start < 1_000_000_000L)
        assertTrue(serverSpin.spin(due, due), "a due tick needs no spin and no park")
    }

    @Test
    fun aWaitNoTickArmedNeverSpins() {
        // A paused server keeps waiting between iterations that fire no tick events: each wait is for a later tick.
        serverSpin.arm(due, window)
        val paused = due + 50_000_000L
        assertFalse(serverSpin.spin(paused, paused - 1))
        assertEquals(30_000_000L, serverSpin.parkNanos(paused, 30_000_000L))
        // Disarmed (no parallel work, lean mode, server stopped): plain vanilla waiting.
        serverSpin.arm(due, 0L)
        assertFalse(serverSpin.spin(due, due - 1))
        assertEquals(30_000_000L, serverSpin.parkNanos(due, 30_000_000L))
        serverSpin.arm(due, window)
        serverSpin.arm(due, 0L)
        assertFalse(serverSpin.spin(due, due - 1))
        assertEquals(0L, serverSpin.armedWindowNanos())
    }

    @Test
    fun aWholeGapWindowNeverParks() {
        serverSpin.arm(due, Long.MAX_VALUE)
        assertTrue(serverSpin.spin(due, due - 40_000))
        assertEquals(0L, serverSpin.parkNanos(due, 45_000_000L))
    }
}
