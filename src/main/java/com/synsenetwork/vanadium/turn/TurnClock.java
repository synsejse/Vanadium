package com.synsenetwork.vanadium.turn;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Which slot is due, derived from the time alone: nobody counts turns to open the next slot. A slot only says what may
 * run. An owner that missed some goes on with the newest. Any thread.
 *
 * <p>After a change of the rate, or after {@link #resume}, call {@link TurnPool#signalAll}: owners wait for times that
 * the old policy gave them. A reader that overlaps a change may still get a slot of the old policy, so an owner
 * compares the slot with the last it ran, and runs only for a greater one.
 */
public final class TurnClock {
    /** {@link #nanosUntil} of a slot that doesn't come while the clock stands still. */
    public static final long NEVER = Long.MAX_VALUE;

    /**
     * @param originNanos when {@code originSlot} began, in {@link System#nanoTime}; while frozen, instead how far into
     *                    the slot the clock stopped
     */
    private record Policy(long originSlot, long originNanos, long nanosPerSlot, boolean frozen) {
        long elapsed(long now) {
            // A reader may have read the time before the change that made this policy.
            return this.frozen ? this.originNanos : Math.max(0, now - this.originNanos);
        }

        long slot(long now) {
            return this.originSlot + this.elapsed(now) / this.nanosPerSlot;
        }

        /** The policy from {@code now} on. The current slot keeps the part of it that is over. */
        Policy changed(long now, long nanosPerSlot, boolean frozen) {
            long part = this.elapsed(now) % this.nanosPerSlot;
            if (nanosPerSlot != this.nanosPerSlot) {
                part = Math.min((long) ((double) part / this.nanosPerSlot * nanosPerSlot), nanosPerSlot - 1);
            }
            return new Policy(this.slot(now), frozen ? part : now - part, nanosPerSlot, frozen);
        }
    }

    private final AtomicReference<Policy> policy;

    /** @param firstSlot the slot that begins now */
    public TurnClock(long firstSlot, long nanosPerSlot) {
        this(firstSlot, nanosPerSlot, System.nanoTime());
    }

    TurnClock(long firstSlot, long nanosPerSlot, long now) {
        checkLength(nanosPerSlot);
        this.policy = new AtomicReference<>(new Policy(firstSlot, now, nanosPerSlot, false));
    }

    /** The newest slot that is due. */
    public long slot() {
        return this.slot(System.nanoTime());
    }

    long slot(long now) {
        return this.policy.get().slot(now);
    }

    /** From {@code now}, in {@link System#nanoTime}, to the start of a slot; zero if it is due. */
    public long nanosUntil(long slot, long now) {
        Policy current = this.policy.get();
        long elapsed = current.elapsed(now);
        long slots = slot - current.originSlot;
        if (slots <= elapsed / current.nanosPerSlot) {
            return 0;
        }
        if (current.frozen || slots > Long.MAX_VALUE / current.nanosPerSlot) {
            return NEVER;
        }
        return slots * current.nanosPerSlot - (now - current.originNanos);
    }

    /** Changes the length of a slot. The current one keeps the part of it that is over. */
    public void setNanosPerSlot(long nanosPerSlot) {
        this.setNanosPerSlot(nanosPerSlot, System.nanoTime());
    }

    void setNanosPerSlot(long nanosPerSlot, long now) {
        checkLength(nanosPerSlot);
        this.policy.updateAndGet(old -> old.changed(now, nanosPerSlot, old.frozen));
    }

    /** Stops the clock within the current slot. */
    public void freeze() {
        this.freeze(System.nanoTime());
    }

    void freeze(long now) {
        this.policy.updateAndGet(old -> old.changed(now, old.nanosPerSlot, true));
    }

    /** Goes on where {@link #freeze} stopped. */
    public void resume() {
        this.resume(System.nanoTime());
    }

    void resume(long now) {
        this.policy.updateAndGet(old -> old.changed(now, old.nanosPerSlot, false));
    }

    public boolean isFrozen() {
        return this.policy.get().frozen;
    }

    private static void checkLength(long nanosPerSlot) {
        if (nanosPerSlot <= 0) {
            throw new IllegalArgumentException("a slot must last at least 1 ns, not " + nanosPerSlot);
        }
    }
}
