package com.synsenetwork.vanadium.live;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WindowTimingTest {
    private static final long MS = 1_000_000;
    private static final long BOUNDARY = 1_000 * MS;
    private static final int FIRST_ID = 101;

    /** Adds a tick that ends so many ms after the boundary. */
    private static void add(TickLog log, long endMillis, long durationMillis) {
        log.add(FIRST_ID + log.size(), durationMillis * MS, BOUNDARY + endMillis * MS);
    }

    @Test
    void gapsSpanAndCountsStartAtTheWindowBoundary() {
        TickLog log = new TickLog(2);
        add(log, 120, 50);
        add(log, 170, 51);
        add(log, 220, 100);
        add(log, 270, 101);
        Map<String, @Nullable Number> columns = WindowTiming.columns(BOUNDARY, log);
        assertEquals(101, columns.get("first_tick"));
        assertEquals(104, columns.get("last_tick"));
        assertEquals(270.0, columns.get("completion_span_ms"));
        assertEquals(4 * 1e9 / (270 * MS), columns.get("completion_tps"));
        // The first gap, from the boundary to the first end, is the longest.
        assertEquals(120.0, columns.get("max_gap_ms"));
        assertEquals(101, columns.get("max_gap_tick"));
        assertEquals(104, columns.get("tick_max_id"));
        // Only what took longer than the limit counts.
        assertEquals(3, columns.get("ticks_over_50ms"));
        assertEquals(1, columns.get("ticks_over_100ms"));
    }

    @Test
    void rollingTpsUsesOnlyCompleteWindowsInsideTheBoundary() {
        // 25 ticks at 50 ms, except one 300 ms gap ending at the 10th tick.
        TickLog log = new TickLog(2);
        long end = 0;
        for (int i = 1; i <= 25; i++) {
            end += i == 10 ? 300 : 50;
            add(log, end, 10);
        }

        // Of 20 ticks in a row, six runs are complete; each contains the 300 ms gap: 19 * 50 + 300 ms.
        assertEquals(20 * 1e9 / ((19 * 50 + 300) * MS), WindowTiming.minRollingTps(BOUNDARY, log, 20));
        // Over a single tick the lowest TPS come from the longest gap.
        assertEquals(1e9 / (300 * MS), WindowTiming.minRollingTps(BOUNDARY, log, 1));
        // All 25 ticks: the only run starts at the boundary itself.
        assertEquals(25 * 1e9 / (end * MS), WindowTiming.minRollingTps(BOUNDARY, log, 25));
        assertNull(WindowTiming.minRollingTps(BOUNDARY, log, 26));

        Map<String, @Nullable Number> columns = WindowTiming.columns(BOUNDARY, log);
        assertEquals(WindowTiming.minRollingTps(BOUNDARY, log, 20), columns.get("rolling_tps_min_20t"));
        assertTrue(columns.containsKey("rolling_tps_min_100t"));
        assertNull(columns.get("rolling_tps_min_100t"));
    }

    @Test
    void emptyWindowsReportNoTicksRatherThanFailing() {
        Map<String, @Nullable Number> columns = WindowTiming.columns(5 * MS, new TickLog());
        assertEquals(-1, columns.get("first_tick"));
        assertEquals(-1, columns.get("max_gap_tick"));
        assertEquals(0.0, columns.get("completion_span_ms"));
        assertEquals(0.0, columns.get("completion_tps"));
        assertNull(columns.get("rolling_tps_min_20t"));
    }

    @Test
    void tickLogGrowsAndClearsWithoutLosingSamples() {
        TickLog log = new TickLog(1);
        for (int i = 0; i < 1_000; i++) {
            log.add(i, i * 2L, i * 3L);
        }
        assertEquals(1_000, log.size());
        assertEquals(999, log.id(999));
        assertEquals(1_998, log.durationNanos(999));
        assertEquals(2_997, log.endNanos(999));
        log.clear();
        assertEquals(0, log.size());
    }

    @Test
    void uptimeClockMatchesTheJvmUptimeMilliseconds() {
        UptimeClock clock = UptimeClock.calibrate();
        assertTrue(clock.uncertainty() >= 0 && clock.uncertainty() < MS,
                "uncertainty " + clock.uncertainty() + " ns");
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        // getUptime truncates to whole milliseconds of the same counter.
        long slack = clock.uncertainty() + 1;
        for (int i = 0; i < 100; i++) {
            long before = clock.now();
            long uptime = runtime.getUptime();
            long after = clock.now();
            assertTrue(uptime * MS <= after + slack && before - slack < (uptime + 1) * MS,
                    "uptime " + uptime + " ms outside [" + before + ", " + after + "] ns ± " + slack);
        }
    }
}
