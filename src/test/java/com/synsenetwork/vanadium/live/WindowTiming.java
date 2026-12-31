package com.synsenetwork.vanadium.live;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * When the ticks of one measured window ended. Its boundary is the end of the tick right before it, the last one of the
 * warm-up or of the previous window, so that windows which follow each other leave no gap between them.
 *
 * <ul>
 * <li>The span reaches from the boundary to the window's last end; the window's TPS are its ticks by its span.
 * <li>A gap is the time from one end to the next, the first one beginning at the boundary. It contains the tick, the
 * wait for its turn and everything the server thread did between the ticks.
 * <li>Rolling TPS over k ticks are taken from every k ticks in a row, none of which reach over the boundary. A window
 * of fewer than k ticks has none.
 * <li>Ticks over 50 or 100 ms are those whose {@code tickServer} took longer than that.
 * </ul>
 */
public final class WindowTiming {
    /** One second at 20 TPS, and the hundred ticks over which vanilla averages MSPT. */
    public static final List<Integer> ROLLING_TICKS = List.of(20, 100);
    private static final long MILLISECOND = 1_000_000;

    private WindowTiming() {
    }

    /**
     * What a window's row says about it. Null: the window is too short for that. An empty one has no tick to name (-1).
     *
     * @param boundary on the clock of the log's ends
     */
    public static Map<String, @Nullable Number> columns(long boundary, TickLog log) {
        int ticks = log.size();
        int over50 = 0;
        int over100 = 0;
        long longest = -1;
        int longestTick = -1;
        long longestGap = 0;
        int longestGapTick = -1;
        long previousEnd = boundary;
        for (int i = 0; i < ticks; i++) {
            long duration = log.durationNanos(i);
            if (duration > 50 * MILLISECOND) {
                over50++;
            }
            if (duration > 100 * MILLISECOND) {
                over100++;
            }
            if (duration > longest) {
                longest = duration;
                longestTick = log.id(i);
            }

            long gap = log.endNanos(i) - previousEnd;
            if (gap > longestGap || longestGapTick == -1) {
                longestGap = gap;
                longestGapTick = log.id(i);
            }
            previousEnd = log.endNanos(i);
        }

        long span = previousEnd - boundary;
        Map<String, @Nullable Number> columns = new LinkedHashMap<>();
        columns.put("first_tick", ticks == 0 ? -1 : log.id(0));
        columns.put("last_tick", ticks == 0 ? -1 : log.id(ticks - 1));
        columns.put("completion_span_ms", span / 1e6);
        columns.put("completion_tps", span > 0 ? ticks * 1e9 / span : 0.0);
        columns.put("ticks_over_50ms", over50);
        columns.put("ticks_over_100ms", over100);
        columns.put("tick_max_id", longestTick);
        columns.put("max_gap_ms", longestGap / 1e6);
        columns.put("max_gap_tick", longestGapTick);
        for (int rolling : ROLLING_TICKS) {
            columns.put("rolling_tps_min_" + rolling + "t", minRollingTps(boundary, log, rolling));
        }
        return columns;
    }

    /** The lowest TPS over so many ticks in a row. */
    static @Nullable Double minRollingTps(long boundary, TickLog log, int ticks) {
        if (ticks <= 0) {
            throw new IllegalArgumentException("Rolling TPS need at least one tick, not " + ticks);
        }
        if (log.size() < ticks) {
            return null;
        }

        long longest = 1;
        for (int last = ticks - 1; last < log.size(); last++) {
            long start = last < ticks ? boundary : log.endNanos(last - ticks);
            longest = Math.max(longest, log.endNanos(last) - start);
        }
        return ticks * 1e9 / longest;
    }
}
