package com.synsenetwork.vanadium.turn;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class PoolUsageTest {
    private static final long SECOND = 1_000_000_000;

    /** With so many turns of ordinary owners and none of others. */
    private static PoolUsage usage(long nanos, long turns, long... busyNanos) {
        long[] byPriority = new long[TurnPriority.values().length];
        byPriority[TurnPriority.ORDINARY.ordinal()] = turns;
        return new PoolUsage(nanos, busyNanos, byPriority);
    }

    @Test
    void coversOnlyWhatCameAfterTheEarlierOne() {
        PoolUsage recent = usage(6 * SECOND, 500, 3 * SECOND, 5 * SECOND, SECOND)
                .since(usage(4 * SECOND, 100, 2 * SECOND, 3 * SECOND, SECOND));

        assertEquals(2.0, recent.seconds());
        assertEquals(400, recent.turns(TurnPriority.ORDINARY));
        assertEquals(200.0, recent.turnsPerSecond(TurnPriority.ORDINARY));
        assertEquals(0, recent.turns(TurnPriority.SESSION));
        assertEquals(1.5, recent.averageBusyWorkers());
        assertEquals(2, recent.usedWorkers());
    }

    /** The long turn of the first worker was seen while it ran and missed as it ended, the second's the other way. */
    @Test
    void aTurnThatIsMissedAtOneEndMakesNoWorkerImpossiblyBusy() {
        PoolUsage recent = usage(5 * SECOND, 1, 0, 9 * SECOND).since(usage(4 * SECOND, 1, 3 * SECOND, 0));

        assertEquals(1.0, recent.averageBusyWorkers());
        assertEquals(1, recent.usedWorkers());
    }

    @Test
    void twoAtTheSameMomentDivideByNothing() {
        PoolUsage usage = usage(SECOND, 7, SECOND);

        PoolUsage none = usage.since(usage);
        assertEquals(0.0, none.averageBusyWorkers());
        assertEquals(0.0, none.turnsPerSecond(TurnPriority.ORDINARY));
    }
}
