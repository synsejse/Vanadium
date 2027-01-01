package com.synsenetwork.vanadium.live;

import net.minecraft.server.MinecraftServer;

import java.util.Arrays;

/** What was measured of each tick between two boundaries, kept as primitives and written out when they end. */
public final class TickLog {
    private static final int INITIAL_CAPACITY = 1024;

    private int size;
    private int[] ids;
    private long[] durations;
    private long[] ends;

    public TickLog() {
        this(INITIAL_CAPACITY);
    }

    TickLog(int capacity) {
        this.ids = new int[capacity];
        this.durations = new long[capacity];
        this.ends = new long[capacity];
    }

    /** Adds the tick that the server has just completed, at {@code endNanos} on the {@link UptimeClock}. */
    public void add(MinecraftServer server, long endNanos) {
        int tick = server.getTickCount();
        this.add(tick, server.getTickTimesNanos()[tick % 100], endNanos);
    }

    /**
     * @param id            the server's tick count
     * @param durationNanos how long vanilla's {@code tickServer} took, which is what MSPT tools show
     * @param endNanos      when the tick was over, on the {@link UptimeClock}: at the fixture's END_SERVER_TICK event
     */
    public void add(int id, long durationNanos, long endNanos) {
        if (this.size == this.ids.length) {
            this.ids = Arrays.copyOf(this.ids, this.size * 2);
            this.durations = Arrays.copyOf(this.durations, this.size * 2);
            this.ends = Arrays.copyOf(this.ends, this.size * 2);
        }
        this.ids[this.size] = id;
        this.durations[this.size] = durationNanos;
        this.ends[this.size] = endNanos;
        this.size++;
    }

    public void clear() {
        this.size = 0;
    }

    public int size() {
        return this.size;
    }

    public int id(int index) {
        return this.ids[index];
    }

    public long durationNanos(int index) {
        return this.durations[index];
    }

    public long endNanos(int index) {
        return this.ends[index];
    }

    /** All durations in nanoseconds, the shortest first. */
    public long[] sortedDurations() {
        long[] sorted = Arrays.copyOf(this.durations, this.size);
        Arrays.sort(sorted);
        return sorted;
    }
}
