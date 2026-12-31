package com.synsenetwork.vanadium.tick

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpinPolicyTest {
    private val long = 2_000_000L
    private val short = 500_000L
    private val hotSpin = 50_000_000L

    private fun SpinPolicy.tickEnded(nanosUntilNextTick: Long, sprinting: Boolean, ranParallel: Boolean = true) =
        tickEnded(nanosUntilNextTick, sprinting, 0L, ranParallel)

    @Test
    fun spinsLongWithoutTickEvents() {
        val policy = SpinPolicy(long, short)
        assertEquals(long, policy.workerSpinNanos())
        assertTrue(policy.isInTick && policy.isUnderPressure)
    }

    @Test
    fun parksBetweenTicksWithSlackAndSpinsShortInsideThem() {
        val policy = SpinPolicy(long, short)
        policy.tickEnded(45_000_000L, sprinting = false)
        assertFalse(policy.isUnderPressure)
        assertEquals(0L, policy.workerSpinNanos(), "workers kept spinning through a sleep")
        policy.tickStarted()
        assertEquals(short, policy.workerSpinNanos())
        policy.tickEnded(long, sprinting = false) // Exactly a long spin of slack still parks.
        assertEquals(0L, policy.workerSpinNanos())
    }

    @Test
    fun spinsLongThroughEveryGapUnderPressure() {
        val policy = SpinPolicy(long, short)
        for ((slack, sprinting) in listOf(-5_000_000L to false, 0L to false, long - 1 to false, 45_000_000L to true)) {
            policy.tickEnded(45_000_000L, sprinting = false)
            policy.tickEnded(slack, sprinting)
            assertTrue(policy.isUnderPressure, "slack $slack, sprinting $sprinting")
            assertEquals(long, policy.workerSpinNanos(), "between ticks: slack $slack, sprinting $sprinting")
            policy.tickStarted()
            assertEquals(long, policy.workerSpinNanos(), "inside a tick: slack $slack, sprinting $sprinting")
        }
        // One tick with slack is enough to relax again.
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(0L, policy.workerSpinNanos())
        policy.tickStarted()
        assertEquals(short, policy.workerSpinNanos())
    }

    @Test
    fun theCallerSpinsThroughLongTailsOnlyUnderPressure() {
        val caller = 10_000_000L
        val policy = SpinPolicy(long, short, hotSpin, caller)
        assertEquals(caller, policy.callerSpinNanos(), "without tick events")
        policy.tickEnded(0L, sprinting = true)
        policy.tickStarted()
        assertEquals(caller, policy.callerSpinNanos(), "sprinting")
        // With slack the caller spins as long as an idle worker would, and no longer.
        policy.tickEnded(45_000_000L, sprinting = false)
        policy.tickStarted()
        assertEquals(short, policy.callerSpinNanos())
        // Behind again: back to the long tail spin.
        policy.tickEnded(-1_000_000L, sprinting = false)
        policy.tickStarted()
        assertEquals(caller, policy.callerSpinNanos())
        // Never shorter than the workers' budget.
        val hot = SpinPolicy(long, short, hotSpin, caller)
        hot.configure(IdleWorkers.HOT)
        hot.tickStarted()
        assertEquals(50_000_000L, hot.callerSpinNanos())
    }

    @Test
    fun balancedParksWorkersUntilTheTickStartsAndTreatsShortGapsAsPressure() {
        val policy = SpinPolicy(long, short)
        assertEquals(IdleWorkers.BALANCED, policy.mode())
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks())
        assertEquals(0L, policy.workerSpinNanos())
        assertTrue(policy.spinUntil() - System.nanoTime() <= 0, "balanced workers kept spinning through the gap")
        // A gap shorter than the long spin is pressure, as in every mode.
        policy.tickEnded(long - 1, sprinting = false)
        assertEquals(SpinPolicy.Gap.PRESSURE, policy.betweenTicks())
        assertEquals(long, policy.workerSpinNanos())
        policy.tickEnded(45_000_000L, sprinting = true)
        assertEquals(SpinPolicy.Gap.PRESSURE, policy.betweenTicks())
    }

    @Test
    fun hotSpinsThroughGapsAndLeanParks() {
        val hot = 50_000_000L
        val policy = SpinPolicy(long, short, hot, 10_000_000L)
        policy.configure(IdleWorkers.HOT)
        policy.tickStarted()
        assertEquals(hot, policy.workerSpinNanos(), "hot workers parked between waves of a tick")
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(SpinPolicy.Gap.SPIN_THROUGH, policy.betweenTicks())
        assertTrue(policy.spinUntil() - System.nanoTime() > 40_000_000L, "spin-through ends before the next tick")
        // A frozen or idle tick ran nothing in parallel: nothing to keep hot.
        policy.tickEnded(45_000_000L, sprinting = false, ranParallel = false)
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks())
        assertTrue(policy.spinUntil() - System.nanoTime() <= 0, "parking left a spin-through in place")
        policy.tickEnded(-1, sprinting = false)
        assertEquals(SpinPolicy.Gap.PRESSURE, policy.betweenTicks())
        assertEquals(hot, policy.workerSpinNanos())

        policy.tickEnded(45_000_000L, sprinting = false)
        policy.configure(IdleWorkers.LEAN)
        policy.tickStarted()
        assertEquals(short, policy.workerSpinNanos())
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks())
        assertEquals(0L, policy.workerSpinNanos())
    }

    @Test
    fun serverSpinsBeforeTicksThatRanParallelWork() {
        val policy = SpinPolicy(long, short)
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(Long.MAX_VALUE, policy.serverWindowNanos(), "a balanced server spins through the whole gap")
        policy.tickEnded(45_000_000L, sprinting = false, ranParallel = false)
        assertEquals(0L, policy.serverWindowNanos(), "an idle or frozen tick made the server spin")
        policy.configure(IdleWorkers.HOT)
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(Long.MAX_VALUE, policy.serverWindowNanos())
        policy.configure(IdleWorkers.LEAN)
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(0L, policy.serverWindowNanos())
    }

    @Test
    fun theProductionPolicyKeepsItsDefaults() {
        val policy = SpinPolicy.fromSystemProperties()
        assertEquals(2_000_000L, policy.workerSpinNanos())
        assertEquals(10_000_000L, policy.callerSpinNanos())
        policy.tickEnded(45_000_000L, sprinting = false)
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks())
        assertEquals(Long.MAX_VALUE, policy.serverWindowNanos(), "balanced spins the server through the gap")
        policy.tickStarted()
        assertEquals(500_000L, policy.workerSpinNanos())
        assertEquals(500_000L, policy.callerSpinNanos())
    }

    @Test
    fun modesParseCaseInsensitively() {
        assertEquals(IdleWorkers.HOT, IdleWorkers.parse(" Hot "))
        assertEquals(IdleWorkers.BALANCED, IdleWorkers.parse("balanced"))
        assertEquals(null, IdleWorkers.parse("warm"))
        assertEquals(listOf("balanced", "hot", "lean"), IdleWorkers.NAMES)
    }
}
