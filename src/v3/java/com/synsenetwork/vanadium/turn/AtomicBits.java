package com.synsenetwork.vanadium.turn;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A fixed number of bits that any thread sets and clears. A thread that stops between two calls holds nobody up, unlike
 * a producer that has reserved a place in a queue and not filled it. All accesses are volatile.
 */
final class AtomicBits {
    private static final VarHandle WORD = MethodHandles.arrayElementVarHandle(long[].class);

    /** Words left free on either side, so that two sets share neither a cache line nor the line fetched with it. */
    private static final int PADDING = 16;

    private final int size;
    private final long[] words;

    AtomicBits(int size) {
        this.size = size;
        this.words = new long[Math.ceilDiv(size, Long.SIZE) + 2 * PADDING];
    }

    int size() {
        return this.size;
    }

    boolean get(int bit) {
        return (this.word(bit) & 1L << bit) != 0;
    }

    void set(int bit) {
        // Writes only when it has to: many threads may set the same bit.
        if (!this.get(bit)) {
            WORD.getAndBitwiseOr(this.words, PADDING + (bit >>> 6), 1L << bit);
        }
    }

    /** Returns whether this call cleared it: of several threads only one gets true. */
    boolean clear(int bit) {
        long mask = 1L << bit;
        return this.get(bit) && ((long) WORD.getAndBitwiseAnd(this.words, PADDING + (bit >>> 6), ~mask) & mask) != 0;
    }

    /** The first bit set from {@code from} on and before {@code to}, or -1. */
    int next(int from, int to) {
        int bit = from;
        while (bit < to) {
            long rest = this.word(bit) >>> bit;
            if (rest != 0) {
                int found = bit + Long.numberOfTrailingZeros(rest);
                return found < to ? found : -1;
            }

            bit = (bit | Long.SIZE - 1) + 1;
        }
        return -1;
    }

    /** Clears the first bit set from {@code from} on, around the end, and returns it, or -1 if it found none. */
    int take(int from) {
        int taken = this.take(from, this.size);
        return taken >= 0 ? taken : this.take(0, from);
    }

    private int take(int from, int to) {
        for (int bit = this.next(from, to); bit >= 0; bit = this.next(bit + 1, to)) {
            if (this.clear(bit)) {
                return bit;
            }
        }
        return -1;
    }

    boolean isEmpty() {
        return this.next(0, this.size) < 0;
    }

    /** How many bits are set. Those that change meanwhile may count or not. */
    int count() {
        int count = 0;
        for (int bit = 0; bit < this.size; bit += Long.SIZE) {
            count += Long.bitCount(this.word(bit));
        }
        return count;
    }

    /** The 64 bits that this one is among. */
    long word(int bit) {
        return (long) WORD.getVolatile(this.words, PADDING + (bit >>> 6));
    }
}
