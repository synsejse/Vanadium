package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SpinPolicyTest {
    /** The budgets of the policies under test, in nanoseconds. */
    private static final long LONG = 2_000_000;
    private static final long SHORT = 500_000;
    private static final long HOT = 50_000_000;
    private static final long CALLER = 10_000_000;

    /** Until the next tick, when the last one was short. */
    private static final long SLACK = 45_000_000;

    @Test
    void spinsLongWithoutTickEvents() {
        SpinPolicy policy = new SpinPolicy(LONG, SHORT);
        assertEquals(LONG, policy.workerSpinNanos());
        assertTrue(policy.isInTick() && policy.isUnderPressure());
    }

    @Test
    void parksBetweenTicksWithSlackAndSpinsShortInsideThem() {
        SpinPolicy policy = new SpinPolicy(LONG, SHORT);
        endTick(policy, SLACK);
        assertFalse(policy.isUnderPressure());
        assertEquals(0, policy.workerSpinNanos(), "workers kept spinning through a sleep");
        policy.tickStarted();
        assertEquals(SHORT, policy.workerSpinNanos());
        // Exactly a long spin of slack still parks.
        endTick(policy, LONG);
        assertEquals(0, policy.workerSpinNanos());
    }

    /** One that ran parallel work. */
    private static void endTick(SpinPolicy policy, long nanosUntilNextTick) {
        policy.tickEnded(nanosUntilNextTick, false, 0, true);
    }

    @Test
    void spinsLongThroughEveryGapUnderPressure() {
        SpinPolicy policy = new SpinPolicy(LONG, SHORT);
        for (long slack : new long[]{-5_000_000, 0, LONG - 1}) {
            endTick(policy, SLACK);
            endTick(policy, slack);
            assertSpinsLong(policy, "slack " + slack);
        }
        endTick(policy, SLACK);
        endSprintingTick(policy, SLACK);
        assertSpinsLong(policy, "sprinting");

        // One tick with slack is enough to relax again.
        endTick(policy, SLACK);
        assertEquals(0, policy.workerSpinNanos());
        policy.tickStarted();
        assertEquals(SHORT, policy.workerSpinNanos());
    }

    private static void endSprintingTick(SpinPolicy policy, long nanosUntilNextTick) {
        policy.tickEnded(nanosUntilNextTick, true, 0, true);
    }

    /** Between ticks and inside the next one. */
    private static void assertSpinsLong(SpinPolicy policy, String lastTick) {
        assertTrue(policy.isUnderPressure(), lastTick);
        assertEquals(LONG, policy.workerSpinNanos(), "between ticks: " + lastTick);
        policy.tickStarted();
        assertEquals(LONG, policy.workerSpinNanos(), "inside a tick: " + lastTick);
    }

    @Test
    void theCallerSpinsThroughLongTailsOnlyUnderPressure() {
        SpinPolicy policy = new SpinPolicy(LONG, SHORT, HOT, CALLER);
        assertEquals(CALLER, policy.callerSpinNanos(), "without tick events");
        endSprintingTick(policy, 0);
        policy.tickStarted();
        assertEquals(CALLER, policy.callerSpinNanos(), "sprinting");
        // With slack the caller spins as long as an idle worker would, and no longer.
        endTick(policy, SLACK);
        policy.tickStarted();
        assertEquals(SHORT, policy.callerSpinNanos());
        // Behind again: back to the long tail spin.
        endTick(policy, -1_000_000);
        policy.tickStarted();
        assertEquals(CALLER, policy.callerSpinNanos());

        // Never shorter than the workers' budget.
        SpinPolicy hot = new SpinPolicy(LONG, SHORT, HOT, CALLER);
        hot.configure(IdleWorkers.HOT);
        hot.tickStarted();
        assertEquals(HOT, hot.callerSpinNanos());
    }

    @Test
    void balancedParksWorkersUntilTheTickStartsAndTreatsShortGapsAsPressure() {
        SpinPolicy policy = new SpinPolicy(LONG, SHORT);
        assertEquals(IdleWorkers.BALANCED, policy.mode());
        endTick(policy, SLACK);
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks());
        assertEquals(0, policy.workerSpinNanos());
        assertTrue(policy.spinUntil() - System.nanoTime() <= 0, "balanced workers kept spinning through the gap");
        // A gap shorter than the long spin is pressure, as in every mode.
        endTick(policy, LONG - 1);
        assertEquals(SpinPolicy.Gap.PRESSURE, policy.betweenTicks());
        assertEquals(LONG, policy.workerSpinNanos());
        endSprintingTick(policy, SLACK);
        assertEquals(SpinPolicy.Gap.PRESSURE, policy.betweenTicks());
    }

    @Test
    void hotSpinsThroughGapsAndLeanParks() {
        SpinPolicy policy = new SpinPolicy(LONG, SHORT, HOT, CALLER);
        policy.configure(IdleWorkers.HOT);
        policy.tickStarted();
        assertEquals(HOT, policy.workerSpinNanos(), "hot workers parked between waves of a tick");
        endTick(policy, SLACK);
        assertEquals(SpinPolicy.Gap.SPIN_THROUGH, policy.betweenTicks());
        assertTrue(policy.spinUntil() - System.nanoTime() > 40_000_000, "spin-through ends before the next tick");
        // A frozen or idle tick ran nothing in parallel: nothing to keep hot.
        endIdleTick(policy, SLACK);
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks());
        assertTrue(policy.spinUntil() - System.nanoTime() <= 0, "parking left a spin-through in place");
        endTick(policy, -1);
        assertEquals(SpinPolicy.Gap.PRESSURE, policy.betweenTicks());
        assertEquals(HOT, policy.workerSpinNanos());

        endTick(policy, SLACK);
        policy.configure(IdleWorkers.LEAN);
        policy.tickStarted();
        assertEquals(SHORT, policy.workerSpinNanos());
        endTick(policy, SLACK);
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks());
        assertEquals(0, policy.workerSpinNanos());
    }

    /** One that ran nothing in parallel. */
    private static void endIdleTick(SpinPolicy policy, long nanosUntilNextTick) {
        policy.tickEnded(nanosUntilNextTick, false, 0, false);
    }

    @Test
    void serverSpinsBeforeTicksThatRanParallelWork() {
        SpinPolicy policy = new SpinPolicy(LONG, SHORT);
        endTick(policy, SLACK);
        assertEquals(Long.MAX_VALUE, policy.serverWindowNanos(), "a balanced server spins through the whole gap");
        endIdleTick(policy, SLACK);
        assertEquals(0, policy.serverWindowNanos(), "an idle or frozen tick made the server spin");
        policy.configure(IdleWorkers.HOT);
        endTick(policy, SLACK);
        assertEquals(Long.MAX_VALUE, policy.serverWindowNanos());
        policy.configure(IdleWorkers.LEAN);
        endTick(policy, SLACK);
        assertEquals(0, policy.serverWindowNanos());
    }

    @Test
    void theProductionPolicyKeepsItsDefaults() {
        SpinPolicy policy = SpinPolicy.fromSystemProperties();
        assertEquals(2_000_000, policy.workerSpinNanos());
        assertEquals(10_000_000, policy.callerSpinNanos());
        endTick(policy, SLACK);
        assertEquals(SpinPolicy.Gap.PARK, policy.betweenTicks());
        assertEquals(Long.MAX_VALUE, policy.serverWindowNanos(), "balanced spins the server through the gap");
        policy.tickStarted();
        assertEquals(500_000, policy.workerSpinNanos());
        assertEquals(500_000, policy.callerSpinNanos());
    }

    @Test
    void modesParseCaseInsensitively() {
        assertEquals(IdleWorkers.HOT, IdleWorkers.parse(" Hot "));
        assertEquals(IdleWorkers.BALANCED, IdleWorkers.parse("balanced"));
        assertNull(IdleWorkers.parse("warm"));
        assertEquals(List.of("balanced", "hot", "lean"), IdleWorkers.NAMES);
    }
}
