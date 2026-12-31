package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WorkerSpinTest {
    /** The budgets of the policies under test, in nanoseconds. */
    private static final long LONG = 2_000_000;
    private static final long SHORT = 500_000;
    private static final long HOT = 50_000_000;
    private static final long CALLER = 10_000_000;

    /** Until the next tick, when the last one was short. */
    private static final long SLACK = 45_000_000;

    @Test
    void spinsLongWithoutTickEvents() {
        WorkerSpin policy = new WorkerSpin(LONG, SHORT);
        assertEquals(LONG, policy.workerSpinNanos());
    }

    @Test
    void parksBetweenTicksWithSlackAndSpinsShortInsideThem() {
        WorkerSpin policy = new WorkerSpin(LONG, SHORT);
        endTick(policy, SLACK);
        assertEquals(0, policy.workerSpinNanos(), "workers kept spinning through a sleep");
        assertTrue(policy.spinUntil() - System.nanoTime() <= 0, "workers kept spinning through the gap");
        policy.tickStarted();
        assertEquals(SHORT, policy.workerSpinNanos());
        // Exactly a long spin of slack still parks.
        endTick(policy, LONG);
        assertEquals(0, policy.workerSpinNanos());
    }

    /** One that ran parallel work. */
    private static void endTick(WorkerSpin policy, long nanosUntilNextTick) {
        policy.tickEnded(nanosUntilNextTick, false, true);
    }

    @Test
    void spinsLongThroughEveryGapUnderPressure() {
        WorkerSpin policy = new WorkerSpin(LONG, SHORT);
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

    private static void endSprintingTick(WorkerSpin policy, long nanosUntilNextTick) {
        policy.tickEnded(nanosUntilNextTick, true, true);
    }

    /** Between ticks and inside the next one. */
    private static void assertSpinsLong(WorkerSpin policy, String lastTick) {
        assertEquals(LONG, policy.workerSpinNanos(), "between ticks: " + lastTick);
        policy.tickStarted();
        assertEquals(LONG, policy.workerSpinNanos(), "inside a tick: " + lastTick);
    }

    @Test
    void theCallerSpinsThroughLongTailsOnlyUnderPressure() {
        WorkerSpin policy = new WorkerSpin(LONG, SHORT, HOT, CALLER);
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
        WorkerSpin hot = new WorkerSpin(LONG, SHORT, HOT, CALLER);
        hot.configure(IdleWorkers.HOT);
        hot.tickStarted();
        assertEquals(HOT, hot.callerSpinNanos());
    }

    @Test
    void hotSpinsThroughGapsAndLeanParks() {
        WorkerSpin policy = new WorkerSpin(LONG, SHORT, HOT, CALLER);
        policy.configure(IdleWorkers.HOT);
        policy.tickStarted();
        assertEquals(HOT, policy.workerSpinNanos(), "hot workers parked between waves of a tick");
        endTick(policy, SLACK);
        assertTrue(policy.spinUntil() - System.nanoTime() > 40_000_000, "spin-through ends before the next tick");
        // A frozen or idle tick ran nothing in parallel: nothing to keep hot.
        endIdleTick(policy, SLACK);
        assertTrue(policy.spinUntil() - System.nanoTime() <= 0, "parking left a spin-through in place");
        endTick(policy, -1);
        assertEquals(HOT, policy.workerSpinNanos());

        endTick(policy, SLACK);
        policy.configure(IdleWorkers.LEAN);
        policy.tickStarted();
        assertEquals(SHORT, policy.workerSpinNanos());
        endTick(policy, SLACK);
        assertEquals(0, policy.workerSpinNanos());
        assertTrue(policy.spinUntil() - System.nanoTime() <= 0, "lean workers kept spinning through the gap");
    }

    /** One that ran nothing in parallel. */
    private static void endIdleTick(WorkerSpin policy, long nanosUntilNextTick) {
        policy.tickEnded(nanosUntilNextTick, false, false);
    }

    @Test
    void serverSpinsBeforeTicksThatRanParallelWork() {
        WorkerSpin policy = new WorkerSpin(LONG, SHORT);
        for (IdleWorkers mode : IdleWorkers.values()) {
            policy.configure(mode);
            endTick(policy, SLACK);
            assertEquals(mode != IdleWorkers.LEAN, policy.serverSpins(), mode.name());
            endIdleTick(policy, SLACK);
            assertFalse(policy.serverSpins(), "an idle or frozen tick made the server spin in " + mode);
        }
    }

    @Test
    void theProductionPolicyKeepsItsDefaults() {
        WorkerSpin policy = WorkerSpin.fromSystemProperties();
        assertEquals(2_000_000, policy.workerSpinNanos());
        assertEquals(10_000_000, policy.callerSpinNanos());
        endTick(policy, SLACK);
        assertEquals(0, policy.workerSpinNanos());
        assertFalse(policy.serverSpins());
        policy.tickStarted();
        assertEquals(500_000, policy.workerSpinNanos());
        assertEquals(500_000, policy.callerSpinNanos());
    }
}
