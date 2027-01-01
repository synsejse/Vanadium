package com.synsenetwork.vanadium.live;

import org.jspecify.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;

/**
 * {@code System.nanoTime()} as the JVM's uptime in nanoseconds: the clock of unified logging's {@code uptime} and
 * {@code uptimenanos} decorations ({@code -Xlog:...:uptimenanos}). Both count HotSpot's monotonic elapsed counter from
 * the JVM's start, which on Linux is the same {@code CLOCK_MONOTONIC} as {@code nanoTime}, so one offset relates them.
 * It is measured once, at the edge where {@code RuntimeMXBean.getUptime()}, whole milliseconds of that counter, steps.
 *
 * @param origin      the {@code nanoTime} at which the JVM started
 * @param uncertainty half the nanoseconds between the two reads around that edge
 */
public record UptimeClock(long origin, long uncertainty) {
    private static final int MEASURED_EDGES = 5;

    /** Measures several edges and keeps the closest pair of reads: a preempted read only moves its own pair apart. */
    public static UptimeClock calibrate() {
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        UptimeClock best = null;
        for (int i = 0; i < MEASURED_EDGES; i++) {
            UptimeClock clock = atNextEdge(runtime);
            if (clock != null && (best == null || clock.uncertainty < best.uncertainty)) {
                best = clock;
            }
        }

        if (best == null) {
            throw new IllegalStateException("JVM uptime did not advance by one millisecond during calibration");
        }
        return best;
    }

    /** Null if a whole millisecond passed between two reads. */
    private static @Nullable UptimeClock atNextEdge(RuntimeMXBean runtime) {
        long previousStart = System.nanoTime();
        long previous = runtime.getUptime();
        while (true) {
            long start = System.nanoTime();
            long uptime = runtime.getUptime();
            long end = System.nanoTime();
            if (uptime == previous) {
                previousStart = start;
                continue;
            }
            if (uptime != previous + 1) {
                return null;
            }

            // The millisecond's edge was crossed after the previous read began and before this one ended.
            long half = (end - previousStart) / 2;
            return new UptimeClock(previousStart + half - uptime * 1_000_000, half);
        }
    }

    public long now() {
        return this.at(System.nanoTime());
    }

    /** A reading of {@code System.nanoTime()} on this clock. */
    public long at(long nanoTime) {
        return nanoTime - this.origin;
    }
}
