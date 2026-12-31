package com.synsenetwork.vanadium.coldexplosion;

import com.synsenetwork.vanadium.live.TickLog;

import java.util.Arrays;

/** Consecutive ticks of a {@link TickLog}, looked up by tick ID ({@code MinecraftServer.tickCount}). */
final class TickSeries {
    private final TickLog log;

    /** The ID of the first tick. */
    private final int first;

    TickSeries(TickLog log) {
        this.log = log;
        this.first = log.size() == 0 ? 0 : log.id(0);
    }

    boolean contains(int tick) {
        int index = tick - this.first;
        return index >= 0 && index < this.log.size() && this.log.id(index) == tick;
    }

    private int index(int tick) {
        if (!this.contains(tick)) {
            throw new IllegalArgumentException("tick " + tick + " was not recorded (recorded " + this.first + ".."
                    + (this.first + this.log.size() - 1) + ")");
        }
        return tick - this.first;
    }

    /** Vanilla {@code tickServer} duration. */
    long nanos(int tick) {
        return this.log.durationNanos(this.index(tick));
    }

    /** When the tick was over, on the log's clock. */
    long endNanos(int tick) {
        return this.log.endNanos(this.index(tick));
    }

    /** The tick's completion gap: from the previous completion to its own (tick, pacing wait and anything between). */
    long gapNanos(int tick) {
        return this.endNanos(tick) - this.endNanos(tick - 1);
    }

    /**
     * Median {@code tickServer} duration of the ticks {@code from} to {@code to} (inclusive; the upper middle for an
     * even count).
     */
    long median(int from, int to) {
        if (to < from) {
            throw new IllegalArgumentException("no ticks from " + from + " to " + to);
        }

        long[] durations = new long[to - from + 1];
        for (int i = 0; i < durations.length; i++) {
            durations[i] = this.nanos(from + i);
        }
        Arrays.sort(durations);
        return durations[durations.length / 2];
    }

    /** The longest {@code tickServer} of the ticks {@code from} to {@code to} (inclusive). */
    long max(int from, int to) {
        long max = this.nanos(from);
        for (int tick = from + 1; tick <= to; tick++) {
            max = Math.max(max, this.nanos(tick));
        }
        return max;
    }

    /**
     * The recorded tick whose completion gap contains {@code uptime} (after the previous completion, up to its own), or
     * -1.
     */
    int tickAt(long uptime) {
        for (int i = 1; i < this.log.size(); i++) {
            if (uptime > this.log.endNanos(i - 1) && uptime <= this.log.endNanos(i)) {
                return this.log.id(i);
            }
        }
        return -1;
    }
}
