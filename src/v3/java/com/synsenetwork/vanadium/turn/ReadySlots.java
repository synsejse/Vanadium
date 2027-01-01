package com.synsenetwork.vanadium.turn;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * The slots of one priority in a {@link TurnShard} that are ready. Few of them are at a time, so a summary says which
 * words of the {@link AtomicBits} are worth a look. Any thread.
 *
 * <p>The summary may name an empty word, but never leaves out a slot whose {@link #set} has returned, whoever stops
 * where:
 * <ul>
 * <li>Who sets a slot announces its word afterwards, also if the word had others: who set those may not have got to it.
 * <li>A word leaves the summary in two steps. A check withdraws {@link #SETTLED}, and only then looks at the word. If
 * it is empty, the check ends by removing it, provided that its part of the summary is as the check left it. Until then
 * the word stays in the summary, so a check that never ends hides nothing.
 * <li>An announcement that finds a check under way settles the word again, which makes the end of that check fail. One
 * that finds the word settled writes nothing: a check can only begin after it, and sees the slot.
 * </ul>
 */
final class ReadySlots {
    private static final VarHandle SUMMARY = MethodHandles.arrayElementVarHandle(long[].class);

    /** Words left free on either side, as in {@link AtomicBits}. */
    private static final int PADDING = 16;

    /** How many words one element of the summary covers, and the same in slots: 512. */
    private static final int WORDS = 8;
    private static final int SLOTS_SHIFT = 9;

    /** For the first word of an element, and shifted for the others: it may have slots. */
    private static final long PRESENT = 1;
    /** Likewise: it is present, and no check has begun since it was last announced. */
    private static final long SETTLED = PRESENT << WORDS;
    private static final long ALL_PRESENT = SETTLED - 1;

    /**
     * Counts checks in the upper 48 bits. A delayed check must never finish in place of a newer one. At saturation
     * the element keeps its hints for the rest of the server's life, at the cost of checking up to eight words.
     */
    private static final long CHECK = 1L << (2 * WORDS);

    /** Apart from {@link #set}, only tests write to it, to stop between the steps. */
    final AtomicBits bits;
    private final long[] summary;

    ReadySlots(int size) {
        this.bits = new AtomicBits(size);
        this.summary = new long[Math.ceilDiv(size, 1 << SLOTS_SHIFT) + 2 * PADDING];
    }

    int size() {
        return this.bits.size();
    }

    void set(int slot) {
        this.bits.set(slot);
        this.announce(slot);
    }

    /** The second step of {@link #set}. */
    void announce(int slot) {
        long announced = (PRESENT | SETTLED) << wordInElement(slot);
        // Writes only when it has to: slots of eight words share the element.
        if ((this.element(slot) & announced) != announced) {
            SUMMARY.getAndBitwiseOr(this.summary, index(slot), announced);
        }
    }

    /** Clears the first slot set from {@code from} on, around the end, and returns it, or -1 if it found none. */
    int take(int from) {
        int taken = this.take(from, this.size());
        return taken >= 0 ? taken : this.take(0, from);
    }

    private int take(int from, int to) {
        for (int slot = this.next(from, to); slot >= 0; slot = this.next(slot + 1, to)) {
            if (this.bits.clear(slot)) {
                return slot;
            }
        }
        return -1;
    }

    boolean isEmpty() {
        return this.next(0, this.size()) < 0;
    }

    /** The first slot set from {@code from} on and before {@code to}, or -1. Removes empty words that it comes by. */
    private int next(int from, int to) {
        int slot = from;
        while (slot < to) {
            long present = (this.element(slot) & ALL_PRESENT) >>> wordInElement(slot);
            if (present == 0) {
                slot = ((slot >>> SLOTS_SHIFT) + 1) << SLOTS_SHIFT;
                continue;
            }

            int skipped = Long.numberOfTrailingZeros(present);
            if (skipped > 0) {
                slot = ((slot >>> 6) + skipped) << 6;
            }
            long word = this.bits.word(slot);
            long rest = word >>> slot;
            if (rest != 0) {
                int found = slot + Long.numberOfTrailingZeros(rest);
                return found < to ? found : -1;
            }

            if (word == 0) {
                this.removeIfEmpty(slot);
            }
            slot = (slot | Long.SIZE - 1) + 1;
        }
        return -1;
    }

    /** Tries once. If others change the summary meanwhile, the word stays in it for the next search. */
    private void removeIfEmpty(int slot) {
        long check = this.beginCheck(slot);
        if (check != 0 && this.bits.word(slot) == 0) {
            this.endCheck(slot, check);
        }
    }

    /** Before the look at the slot's word. Returns what {@link #endCheck} needs, or 0 if there is nothing to check. */
    long beginCheck(int slot) {
        long seen = this.element(slot);
        int word = wordInElement(slot);
        if ((seen & PRESENT << word) == 0 || (seen & -CHECK) == -CHECK) {
            return 0;
        }
        if ((seen & SETTLED << word) == 0) {
            // Another check has begun, and nobody announced the word since. This one can go on from there.
            return seen;
        }

        long check = (seen & ~(SETTLED << word)) + CHECK;
        return SUMMARY.compareAndSet(this.summary, index(slot), seen, check) ? check : 0;
    }

    /** After the slot's word was seen empty. Returns whether the word has left the summary. */
    boolean endCheck(int slot, long check) {
        return SUMMARY.compareAndSet(this.summary, index(slot), check, check & ~(PRESENT << wordInElement(slot)));
    }

    /** The element of the summary that the slot's word belongs to. */
    private long element(int slot) {
        return (long) SUMMARY.getVolatile(this.summary, index(slot));
    }

    private static int index(int slot) {
        return PADDING + (slot >>> SLOTS_SHIFT);
    }

    private static int wordInElement(int slot) {
        return slot >>> 6 & WORDS - 1;
    }
}
