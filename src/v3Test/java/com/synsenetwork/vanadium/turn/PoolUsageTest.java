package com.synsenetwork.vanadium.turn;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class PoolUsageTest {
    private static final long SECOND = 1_000_000_000;

    /** With so many turns of ordinary owners and none of others. */
    private static PoolUsage usage(long nanos, long turns, long... busyNanos) {
        long[] byPriority = new long[TurnPriority.values().length];
        byPriority[TurnPriority.ORDINARY.ordinal()] = turns;
        return new PoolUsage(nanos, busyNanos, byPriority, new long[byPriority.length],
                new long[byPriority.length][DelayBuckets.COUNT]);
    }

    /** Turns of players that began after these delays, so many of them on another worker than their home. */
    private static PoolUsage delayed(long awayTurns, long... delays) {
        int priorities = TurnPriority.values().length;
        long[] awayByPriority = new long[priorities];
        awayByPriority[TurnPriority.PLAYER.ordinal()] = awayTurns;
        long[][] buckets = new long[priorities][DelayBuckets.COUNT];
        for (long delay : delays) {
            buckets[TurnPriority.PLAYER.ordinal()][DelayBuckets.of(delay)]++;
        }
        return new PoolUsage(SECOND, new long[1], new long[priorities], awayByPriority, buckets);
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

    /** Delays below 16 ns have a bucket each, so they are exact. */
    @Test
    void aQuantileIsTheLongestDelayOfItsShare() {
        PoolUsage usage = delayed(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10);

        assertEquals(10, usage.begunTurns(TurnPriority.PLAYER));
        assertEquals(1, usage.delayQuantile(TurnPriority.PLAYER, 0.01));
        assertEquals(5, usage.delayQuantile(TurnPriority.PLAYER, 0.5));
        assertEquals(6, usage.delayQuantile(TurnPriority.PLAYER, 0.51));
        assertEquals(10, usage.delayQuantile(TurnPriority.PLAYER, 0.95));
        assertEquals(10, usage.delayQuantile(TurnPriority.PLAYER, 1));
        assertEquals(0, usage.delayQuantile(TurnPriority.SESSION, 0.5));
        assertThrows(IllegalArgumentException.class, () -> usage.delayQuantile(TurnPriority.PLAYER, 0));
        assertThrows(IllegalArgumentException.class, () -> usage.delayQuantile(TurnPriority.PLAYER, 99));
        assertThrows(IllegalArgumentException.class, () -> usage.delayQuantile(TurnPriority.PLAYER, Double.NaN));
    }

    /** The longest wait of all came before, so it is none of the recent ones. */
    @Test
    void delaysAndAwayTurnsCoverOnlyWhatCameAfterTheEarlierOne() {
        PoolUsage recent = delayed(3, 2, SECOND, 4, 4, 6, 7).since(delayed(2, 2, SECOND));

        assertEquals(4, recent.begunTurns(TurnPriority.PLAYER));
        assertEquals(7, recent.delayQuantile(TurnPriority.PLAYER, 1));
        assertEquals(4, recent.delayQuantile(TurnPriority.PLAYER, 0.5));
        assertEquals(0.25, recent.awayShare(TurnPriority.PLAYER));
        assertEquals(0.0, recent.awayShare(TurnPriority.SESSION));
    }

    @Test
    void aTurnThatIsMissedAtOneEndKeepsTheAwayShareWithinBounds() {
        assertEquals(1.0, delayed(2, 5).awayShare(TurnPriority.PLAYER));
        assertEquals(0.0, delayed(1, 5, 5).since(delayed(2, 5)).awayShare(TurnPriority.PLAYER));
    }
}
