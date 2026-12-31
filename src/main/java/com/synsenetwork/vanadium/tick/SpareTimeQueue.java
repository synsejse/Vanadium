package com.synsenetwork.vanadium.tick;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Work that can wait, done by the server thread in small steps while it has nothing else to do between two ticks.
 * Players' packets and chunk tasks come first, and no step starts shortly before the next tick. A server without spare
 * time still does one slice per tick, so the work always ends.
 *
 * <p>What a player waits for shares the time between ticks with the chunk tasks instead ({@link #takeTurn}). For the
 * server thread only.
 */
public final class SpareTimeQueue {
    /** Short, because a player's packet waits for the end of it. */
    private static final long SLICE_NANOS = 500_000;

    /** Longer than a slice and its last step, so that the next tick starts on time. */
    private static final long RESERVED_NANOS = 2_000_000;

    /** Something to do in small steps. */
    @FunctionalInterface
    public interface Work {
        /** Does a small part of the work; false when none is left. */
        boolean step();
    }

    private final Deque<Work> queue = new ArrayDeque<>();
    private final Deque<Work> urgent = new ArrayDeque<>();

    /** Whether a slice ran since the last wait for a tick ended. */
    private boolean used;
    private boolean stopped;

    /** How much more time than the chunk tasks the urgent work has had, in nanoseconds. */
    private long ahead;

    private boolean autosaving;

    /**
     * True while vanilla's autosave runs: what it would save in one go is {@link #add}ed here instead, piece by piece.
     */
    public boolean isAutosaving() {
        return this.autosaving;
    }

    public void setAutosaving(boolean autosaving) {
        this.autosaving = autosaving;
    }

    public void add(Work work) {
        if (!this.stopped) {
            this.queue.addLast(work);
        }
    }

    /** Adds {@code work} a player waits for: it goes before what was {@link #add}ed. */
    public void addUrgent(Work work) {
        if (!this.stopped) {
            this.urgent.addLast(work);
        }
    }

    /**
     * Drops what is left and whatever comes later. A stopping server saves everything itself, nobody travels or joins
     * any more, and a search that asked for its chunks again would keep it from stopping.
     */
    public void stop() {
        this.stopped = true;
        this.queue.clear();
        this.urgent.clear();
    }

    public boolean isEmpty() {
        return this.urgent.isEmpty() && this.queue.isEmpty();
    }

    /**
     * Works for a slice when there is work and {@code nanosLeft}, the time before the next tick, is enough; otherwise
     * returns false.
     */
    public boolean use(long nanosLeft) {
        if (this.isEmpty() || nanosLeft < RESERVED_NANOS) {
            return false;
        }

        this.runSlice();
        return true;
    }

    /**
     * Before the server runs a chunk task: does a slice of urgent work instead when that is due; otherwise returns
     * false.
     */
    public boolean takeTurn() {
        if (this.urgent.isEmpty() || this.ahead > 0) {
            return false;
        }

        long start = System.nanoTime();
        this.runSlice();
        this.ahead += System.nanoTime() - start;
        return true;
    }

    /** A chunk task has taken {@code nanos}. */
    public void chunksWorked(long nanos) {
        this.ahead = this.urgent.isEmpty() ? 0 : this.ahead - nanos;
    }

    /** The server has stopped waiting for the next tick. */
    public void waitEnded() {
        if (!this.used) {
            this.runSlice();
        }
        this.used = false;
    }

    private void runSlice() {
        this.used = true;
        long end = System.nanoTime() + SLICE_NANOS;
        while (!this.isEmpty() && System.nanoTime() < end) {
            Deque<Work> works = this.urgent.isEmpty() ? this.queue : this.urgent;
            // Not in the queue while it runs: a step that fails must not run again, and one that waits not inside
            // itself.
            Work work = works.removeFirst();
            if (work.step()) {
                works.addFirst(work);
            }
        }
    }
}
