package com.synsenetwork.vanadium.turn;

import java.util.function.IntConsumer;

/**
 * When the slots of one {@link TurnShard} have to be looked at again. Any thread adds, and any thread sweeps, several
 * at once too. An entry is a bit that says "look at this slot then": its owner's deadline decides what happens. So an
 * entry too many does no harm, and a deadline further away than the wheel reaches is looked at on the way.
 *
 * <p>Times are nanoseconds since the pool's start, ticks are {@link #TICK_NANOS} long and count from there.
 */
final class TimerWheel {
    /** Resolution of the wheel, in nanoseconds. */
    static final long TICK_NANOS = 1_000_000;

    /** Nothing is waiting. */
    static final long NONE = Long.MAX_VALUE;

    private static final int BUCKETS = 128;

    /** How far ahead an entry goes: over the 50 ms of a vanilla tick, so that waiting for the next takes one entry. */
    static final int HORIZON_TICKS = 55;

    /** How many ticks stay open so a slightly late addition still falls in the next sweep. */
    private static final int OVERLAP_TICKS = 8;

    private final int slots;

    /** For each bucket, which slots to look at. */
    private final AtomicBits entries;
    /** Buckets that may have entries. Set after the entry, cleared before the last look at the bucket. */
    private final AtomicBits occupied = new AtomicBits(BUCKETS);

    /** All ticks up to this one have been swept. Only a hint: a lower value sweeps more than needed. */
    private volatile long swept;

    /** @param slots a multiple of 64, so that no two buckets share a word */
    TimerWheel(int slots) {
        this.slots = slots;
        this.entries = new AtomicBits(Math.multiplyExact(slots, BUCKETS));
    }

    /** Returns when the slot will be looked at: up to a tick after {@code deadline}, or before it if that is far. */
    long add(int slot, long deadline, long now) {
        long currentTick = now / TICK_NANOS;
        long tick = Math.clamp(Math.ceilDiv(deadline, TICK_NANOS), currentTick, currentTick + HORIZON_TICKS);
        while (true) {
            tick = Math.max(tick, this.swept);
            int bucket = (int) (tick % BUCKETS);
            this.entries.set(bucket * this.slots + slot);
            this.occupied.set(bucket);
            // A sweep may have passed this bucket while the caller was descheduled. Another entry is harmless,
            // since only the owner can consume its deadline.
            if (tick >= this.firstUnswept()) {
                return tick * TICK_NANOS;
            }
        }
    }

    /** When to {@link #sweep} next; not after now if that is due, and {@link #NONE} if there is no entry. */
    long nextSweep() {
        long first = this.firstUnswept();
        int start = (int) (first % BUCKETS);
        int bucket = this.occupied.next(start, BUCKETS);
        if (bucket < 0) {
            bucket = this.occupied.next(0, start);
            if (bucket < 0) {
                return NONE;
            }
            bucket += BUCKETS;
        }
        return (first + bucket - start) * TICK_NANOS;
    }

    /**
     * Hands over the slots to look at by now, one at a time: a thread that stops in between has at most one in its
     * hands, and others find the rest.
     */
    void sweep(long now, IntConsumer look) {
        long currentTick = now / TICK_NANOS;
        if (this.nextSweep() <= now) {
            for (long tick = Math.max(this.firstUnswept(), currentTick - BUCKETS + 1); tick <= currentTick; tick++) {
                int bucket = (int) (tick % BUCKETS);
                if (this.occupied.get(bucket)) {
                    this.sweepBucket(bucket, look);
                }
            }
        } else if (currentTick - this.swept < OVERLAP_TICKS) {
            // Nothing was due, and not every look at the wheel should write to it.
            return;
        }

        if (currentTick > this.swept) {
            this.swept = currentTick;
        }
    }

    private void sweepBucket(int bucket, IntConsumer look) {
        int first = bucket * this.slots;
        int end = first + this.slots;
        for (int entry = this.entries.next(first, end); entry >= 0; entry = this.entries.next(entry + 1, end)) {
            if (this.entries.clear(entry)) {
                look.accept(entry - first);
            }
        }

        // An entry added meanwhile may have found the bucket occupied.
        this.occupied.clear(bucket);
        if (this.entries.next(first, end) >= 0) {
            this.occupied.set(bucket);
        }
    }

    private long firstUnswept() {
        return Math.max(0, this.swept - OVERLAP_TICKS + 1);
    }
}
