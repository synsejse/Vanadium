package com.synsenetwork.vanadium.turn;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Most of these take the steps of several threads one by one, on one thread: where a step is missing, its thread has
 * stopped there.
 */
@Timeout(60)
final class ReadySlotsTest {
    /** What a server with 8 workers has per shard. */
    private static final int SIZE = 8192;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** A check of a word that was seen empty, and hasn't ended. */
    private record Check(int slot, long state) {
    }

    private final ReadySlots slots = new ReadySlots(SIZE);

    @Test
    void takesInOrderAroundTheEnd() {
        int[] set = {0, 63, 64, 1023, 1024, 5000, SIZE - 1};
        for (int slot : set) {
            this.slots.set(slot);
        }

        for (int slot : new int[] {1023, 1024, 5000, SIZE - 1, 0, 63, 64}) {
            assertEquals(slot, this.slots.take(1000));
        }
        assertEquals(-1, this.slots.take(1000));
        assertTrue(this.slots.isEmpty());
    }

    /** The search begins in the middle of the only word with a slot, and has to come back to it. */
    @Test
    void findsASlotBeforeTheStartInTheSameWord() {
        this.slots.set(130);

        assertEquals(130, this.slots.take(140));
        assertEquals(-1, this.slots.take(140));
    }

    @Test
    void aSizeBelowOneElementWorks() {
        ReadySlots few = new ReadySlots(64);
        few.set(63);

        assertEquals(63, few.take(5));
        assertTrue(few.isEmpty());
    }

    /** The first has set its slot and not announced it. The word isn't empty for the second, which announces it. */
    @Test
    void aStoppedProducerHidesNoNeighbour() {
        this.slots.bits.set(70);

        this.slots.set(71);

        assertEquals(71, this.slots.take(71));
        assertFalse(this.slots.isEmpty());
    }

    /** Two threads for one slot: the second finds it set and has to announce it all the same. */
    @Test
    void whoFindsTheSlotSetAnnouncesItToo() {
        this.slots.bits.set(70);

        this.slots.set(70);

        assertEquals(70, this.slots.take(0));
    }

    /** A neighbour's announcement let the slot be taken, and perhaps reused, before its own producer went on. */
    @Test
    void aLateAnnouncementNeitherInventsNorHidesASlot() {
        this.slots.bits.set(70);
        this.slots.set(71);
        assertEquals(70, this.slots.take(0));
        assertEquals(71, this.slots.take(0));
        assertTrue(this.slots.isEmpty());

        this.slots.announce(70);
        assertEquals(-1, this.slots.take(0));

        this.slots.set(70);
        this.slots.announce(70);
        assertEquals(70, this.slots.take(0));
        assertEquals(-1, this.slots.take(0));
    }

    /** The consumer stops after its check began, and never goes on. */
    @Test
    void aStoppedCheckHidesNothing() {
        this.emptyWord(70);
        assertNotEquals(0, this.slots.beginCheck(70));

        this.slots.set(71);

        assertFalse(this.slots.isEmpty());
        assertEquals(71, this.slots.take(0));
        assertTrue(this.slots.isEmpty());
    }

    /** The consumer has seen the word empty and stops right before it removes it. */
    @Test
    void aCheckDoesNotRemoveAWordSetMeanwhile() {
        this.emptyWord(70);
        long check = this.slots.beginCheck(70);
        assertEquals(0, this.slots.bits.word(70));

        this.slots.set(71);

        assertFalse(this.slots.endCheck(70, check));
        assertEquals(71, this.slots.take(0));
    }

    /** The slot is set before the check ends and announced after it. */
    @Test
    void anAnnouncementAfterTheRemovalBringsTheWordBack() {
        this.emptyWord(70);
        long check = this.slots.beginCheck(70);
        assertEquals(0, this.slots.bits.word(70));
        this.slots.bits.set(71);
        assertTrue(this.slots.endCheck(70, check));

        this.slots.announce(71);

        assertEquals(71, this.slots.take(0));
    }

    /** The producer writes nothing to the summary, as the word is settled, so the check has to see its slot. */
    @Test
    void aCheckThatBeginsAfterAnAnnouncementSeesTheSlot() {
        this.emptyWord(70);
        this.slots.set(71);

        assertNotEquals(0, this.slots.beginCheck(70));

        assertNotEquals(0, this.slots.bits.word(70));
        assertEquals(71, this.slots.take(0));
    }

    /** All is as the first check left it, except that another one began: that one saw a slot, and the first did not. */
    @Test
    void anOldCheckDoesNotEndInPlaceOfALaterOne() {
        this.emptyWord(70);
        long old = this.slots.beginCheck(70);
        assertEquals(0, this.slots.bits.word(70));
        this.slots.set(71);
        long later = this.slots.beginCheck(70);
        assertNotEquals(0, later);

        assertFalse(this.slots.endCheck(70, old));

        assertEquals(71, this.slots.take(0));
    }

    /** Even a server that uses up a word's check numbers cannot repeat one held by a stalled worker. */
    @Test
    void aFullCounterKeepsTheHint() {
        this.emptyWord(70);
        long old = this.slots.beginCheck(70);
        assertNotEquals(0, old);

        long[] summary = Reflection.get(Reflection.field(ReadySlots.class, "summary"), this.slots);
        for (int i = 0; i < summary.length; i++) {
            if (summary[i] == old) {
                summary[i] |= -1L << 16;
            }
        }
        this.slots.set(71);
        assertEquals(0, this.slots.beginCheck(70));
        assertFalse(this.slots.endCheck(70, old));
        assertEquals(71, this.slots.take(0));
        assertTrue(this.slots.isEmpty());
    }

    /** Two consumers share a check. Once one has removed the word, the other must not remove what came after. */
    @Test
    void onlyOneOfTwoChecksRemovesAWord() {
        this.emptyWord(70);
        long first = this.slots.beginCheck(70);
        long second = this.slots.beginCheck(70);
        assertEquals(first, second);
        assertEquals(0, this.slots.bits.word(70));
        assertTrue(this.slots.endCheck(70, first));

        this.slots.set(71);

        assertFalse(this.slots.endCheck(70, second));
        assertEquals(71, this.slots.take(0));
    }

    /** They share an element of the summary, so the check fails. It must not take the other word along. */
    @Test
    void aCheckLeavesTheOtherWordsAlone() {
        this.emptyWord(70);
        long check = this.slots.beginCheck(70);

        this.slots.set(200);

        assertFalse(this.slots.endCheck(70, check));
        assertEquals(200, this.slots.take(0));
        assertTrue(this.slots.isEmpty());
    }

    /**
     * Random steps of producers and consumers that stop anywhere, against a plain set. A search may or may not find a
     * slot that wasn't announced, but must not pass by one that was.
     */
    @Test
    void randomStepsNeverHideAnAnnouncedSlot() {
        for (int seed = 0; seed < 200; seed++) {
            this.checkRandomSteps(new Random(seed), "seed " + seed);
        }
    }

    private void checkRandomSteps(Random random, String run) {
        // Two elements of the summary and a part of a third, with few slots in use so that words are often empty.
        int size = 2048 + 64;
        int[] used = random.ints(24, 0, size).distinct().toArray();
        ReadySlots tested = new ReadySlots(size);
        BitSet set = new BitSet();
        BitSet announced = new BitSet();
        List<Integer> unannounced = new ArrayList<>();
        List<Check> checks = new ArrayList<>();

        for (int step = 0; step < 5_000; step++) {
            int slot = used[random.nextInt(used.length)];
            switch (random.nextInt(7)) {
                case 0 -> {
                    tested.set(slot);
                    set.set(slot);
                    announced.set(slot);
                }
                case 1 -> {
                    tested.bits.set(slot);
                    set.set(slot);
                    unannounced.add(slot);
                }
                case 2 -> {
                    if (!unannounced.isEmpty()) {
                        int late = unannounced.remove(random.nextInt(unannounced.size()));
                        tested.announce(late);
                        if (set.get(late)) {
                            announced.set(late);
                        }
                    }
                }
                case 3 -> {
                    long state = tested.beginCheck(slot);
                    if (state != 0 && tested.bits.word(slot) == 0) {
                        checks.add(new Check(slot, state));
                    }
                }
                case 4 -> {
                    if (!checks.isEmpty()) {
                        Check check = checks.remove(random.nextInt(checks.size()));
                        tested.endCheck(check.slot(), check.state());
                    }
                }
                case 5 -> {
                    int from = random.nextInt(size);
                    int taken = tested.take(from);
                    int expected = firstFrom(announced, from);
                    if (taken < 0) {
                        assertEquals(-1, expected, run);
                    } else {
                        assertTrue(set.get(taken), run);
                        assertTrue(expected < 0
                                || Math.floorMod(taken - from, size) <= Math.floorMod(expected - from, size), run);
                        set.clear(taken);
                        announced.clear(taken);
                    }
                }
                default -> {
                    boolean empty = tested.isEmpty();
                    assertFalse(empty && !announced.isEmpty(), run);
                    assertFalse(!empty && set.isEmpty(), run);
                }
            }
        }

        // Everyone goes on. Then it has to be exact.
        for (int late : unannounced) {
            tested.announce(late);
        }
        for (Check check : checks) {
            tested.endCheck(check.slot(), check.state());
        }
        for (int slot = set.nextSetBit(0); slot >= 0; slot = set.nextSetBit(slot + 1)) {
            assertEquals(slot, tested.take(0), run);
        }
        assertEquals(-1, tested.take(0), run);
    }

    /**
     * Two threads set slots of one word, and each takes only its own: a search that begins at a set slot has to return
     * it at once. Two others search all the time, which removes the word whenever it is empty.
     */
    @Test
    void aSlotIsFoundAsSoonAsItIsSet() {
        int owners = 2;
        AtomicInteger finished = new AtomicInteger();
        AtomicBoolean failed = new AtomicBoolean();
        Threads.runTogether(2 * owners, LIMIT, index -> {
            if (index >= owners) {
                while (finished.get() < owners && !failed.get()) {
                    this.slots.isEmpty();
                }
                return;
            }

            try {
                for (int i = 0; i < 200_000; i++) {
                    this.slots.set(70 + index);
                    assertEquals(70 + index, this.slots.take(70 + index));
                }
                finished.incrementAndGet();
            } catch (AssertionError e) {
                failed.set(true);
                throw e;
            }
        });
        assertTrue(this.slots.isEmpty());
    }

    /** Leaves the slot's word empty and in the summary, as a take does. */
    private void emptyWord(int slot) {
        this.slots.set(slot);
        assertEquals(slot, this.slots.take(slot));
    }

    private static int firstFrom(BitSet set, int from) {
        int slot = set.nextSetBit(from);
        return slot >= 0 ? slot : set.nextSetBit(0);
    }
}
