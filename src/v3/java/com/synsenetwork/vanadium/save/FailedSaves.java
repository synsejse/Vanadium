package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;

import java.util.concurrent.TimeUnit;

/**
 * The chunks of one storage whose newest data could not be copied for the disk, and when to try each again. Who saves
 * everything tries them at once. In between, one that fails again keeps the others waiting for a moment, so thousands
 * of them can't take a tick. With too many of them the server has to stop.
 *
 * <p>Chunks are packed positions, and times are of {@code Util.getMillis}. Knows nothing of the live world, so that it
 * can be tested without it. Server thread.
 */
public final class FailedSaves {
    /** From a failure to the next attempt. Each failure logs an error. Chosen, not measured. */
    static final long RETRY_MILLIS = TimeUnit.MINUTES.toMillis(1);

    /** From any failure to the next attempt of another chunk that has failed before. One tick. */
    static final long SPACING_MILLIS = 50;

    /** Chunks that are kept after a failure. With more of them the server has to stop. Chosen, not measured. */
    public static final int MAX_FAILED = 512;

    /** From when on each may be tried again. The one that failed first is first. */
    private final Long2LongLinkedOpenHashMap retryMillis = new Long2LongLinkedOpenHashMap();

    /** When any of them may be tried again. */
    private long nextRetryMillis = Long.MIN_VALUE;

    public void noteFailed(long chunk, long nowMillis) {
        this.retryMillis.putAndMoveToLast(chunk, nowMillis + RETRY_MILLIS);
        this.nextRetryMillis = nowMillis + SPACING_MILLIS;
    }

    public void noteSaved(long chunk) {
        this.retryMillis.remove(chunk);
    }

    /** None is dropped for it. */
    public boolean hasTooMany() {
        return this.retryMillis.size() > MAX_FAILED;
    }

    /** Whether the chunk has not failed, or its next attempt is due. */
    public boolean mayTry(long chunk, long nowMillis) {
        return !this.retryMillis.containsKey(chunk)
                || this.nextRetryMillis <= nowMillis && this.retryMillis.get(chunk) <= nowMillis;
    }

    /** Whether {@link #first} may be tried again. False if there is none. */
    public boolean isFirstDue(long nowMillis) {
        return !this.retryMillis.isEmpty() && this.mayTry(this.first(), nowMillis);
    }

    /** The one that has waited the longest. There has to be one. */
    public long first() {
        return this.retryMillis.firstLongKey();
    }

    /** A view that can't be changed. */
    public LongSet chunks() {
        return LongSets.unmodifiable(this.retryMillis.keySet());
    }
}
