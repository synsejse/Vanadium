package com.synsenetwork.vanadium.coldexplosion;

import com.synsenetwork.vanadium.live.TickLog;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TickSeriesTest {
    private static final long MS = 1_000_000;

    /** Ticks 41.. taking so many ms each and completing every 50 ms from 1,000 ms. */
    private static TickSeries series(long... durations) {
        TickLog log = new TickLog();
        for (int i = 0; i < durations.length; i++) {
            log.add(41 + i, durations[i] * MS, (1_000 + 50 * i) * MS);
        }
        return new TickSeries(log);
    }

    @Test
    void ticksAreFoundByIdWithTheirGapsAndStatistics() {
        TickSeries ticks = series(10, 12, 300, 11, 9);
        assertEquals(300 * MS, ticks.nanos(43));
        assertEquals(50 * MS, ticks.gapNanos(43));
        // Median of 10, 12, 300 is 12; of four values the upper middle.
        assertEquals(12 * MS, ticks.median(41, 43));
        assertEquals(12 * MS, ticks.median(41, 44));
        assertEquals(300 * MS, ticks.max(42, 45));
        assertTrue(ticks.contains(45));
        assertFalse(ticks.contains(46));
        assertThrows(IllegalArgumentException.class, () -> ticks.nanos(40));
        // The first tick has no recorded previous completion.
        assertThrows(IllegalArgumentException.class, () -> ticks.gapNanos(41));
    }

    @Test
    void anUptimeBelongsToTheTickWhoseGapEndsAtOrAfterIt() {
        TickSeries ticks = series(10, 10, 10);
        assertEquals(42, ticks.tickAt(1_000 * MS + 1));
        assertEquals(42, ticks.tickAt(1_050 * MS));
        assertEquals(43, ticks.tickAt(1_050 * MS + 1));
        assertEquals(-1, ticks.tickAt(1_000 * MS));
        assertEquals(-1, ticks.tickAt(1_200 * MS));
    }
}
