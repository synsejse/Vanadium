package com.synsenetwork.vanadium.publication;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** All keys share one bucket here, where every change meets every other one. */
@Timeout(60)
final class SlotsTest {
    private static final Kind<Integer> COUNT = Kind.saved(1, "count");
    private static final Kind<Integer> INDEX = Kind.inMemory(2, "index");
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final Slots slots = new Slots(1);

    private static SlotKey<Integer> key(long low) {
        return new SlotKey<>(0, COUNT, low);
    }

    private Slot<Integer> slotByParts(SlotKey<Integer> key) {
        return this.slots.slot(key.dimension(), key.kind(), key.high(), key.low());
    }

    /** Equal keys are made anew each time: a lookup has to go by their value. */
    private static List<SlotKey<Integer>> mixedKeys() {
        long[] numbers = {0, 1, -1, Long.MIN_VALUE, Long.MAX_VALUE, 1L << 32, -1L << 32};
        List<SlotKey<Integer>> keys = new ArrayList<>();
        for (int dimension = -1; dimension <= 1; dimension++) {
            for (long high : numbers) {
                for (long low : numbers) {
                    keys.add(new SlotKey<>(dimension, COUNT, high, low));
                    keys.add(new SlotKey<>(dimension, INDEX, high, low));
                }
            }
        }
        return keys;
    }

    @Test
    void keysOfOneBucketKeepTheirOwnSlots() {
        List<Slot<Integer>> created = new ArrayList<>();
        for (SlotKey<Integer> key : mixedKeys()) {
            created.add(this.slots.slot(key));
        }

        // Takes them from the front, the middle and the end of the chain.
        List<SlotKey<Integer>> keys = mixedKeys();
        for (int i = 0; i < keys.size(); i++) {
            assertEquals(keys.get(i), created.get(i).key());
            assertSame(created.get(i), this.slots.slot(keys.get(i)));
            if (i % 3 == 0) {
                assertTrue(this.slots.forget(created.get(i)));
            }
        }
        for (int i = 0; i < keys.size(); i++) {
            Slot<Integer> found = this.slots.slot(keys.get(i));
            if (i % 3 == 0) {
                assertNotSame(created.get(i), found);
            } else {
                assertSame(created.get(i), found);
            }
        }
    }

    /** Whichever lookup comes first makes the slot, with the key that the other one would have given it. */
    @Test
    void theKeyAndItsPartsLeadToTheSameSlot() {
        List<SlotKey<Integer>> keys = mixedKeys();
        for (int i = 0; i < keys.size(); i++) {
            SlotKey<Integer> key = keys.get(i);
            Slot<Integer> created = i % 2 == 0 ? this.slotByParts(key) : this.slots.slot(key);
            assertSame(created, this.slotByParts(key));
            assertSame(created, this.slots.slot(key));

            assertEquals(key, created.key());
            assertEquals(key.hashCode(), created.key().hashCode());
            assertEquals(0, key.compareTo(created.key()));
        }
    }

    /** Terrain is looked up several times per step of every mob. */
    @Test
    void lookingUpSlotsByPartsAllocatesNothing() {
        List<SlotKey<Integer>> keys = mixedKeys();
        for (SlotKey<Integer> key : keys) {
            this.slots.slot(key);
        }

        assertEquals(0, AllocatedBytes.least(() -> {
            for (int i = 0; i < keys.size(); i++) {
                this.slotByParts(keys.get(i));
            }
        }));

        // Slots that are made and kept show that the JVM counts.
        AtomicInteger next = new AtomicInteger();
        assertTrue(AllocatedBytes.least(() -> this.slots.slot(2, COUNT, 0, next.incrementAndGet())) > 0);
    }

    /** A first lookup that made a slot would be seen by the second one. */
    @Test
    void findingMakesNoSlot() {
        for (SlotKey<Integer> key : mixedKeys()) {
            assertNull(this.slots.find(key.dimension(), key.kind(), key.high(), key.low()));
            assertNull(this.slots.find(key.dimension(), key.kind(), key.high(), key.low()));
        }
        for (SlotKey<Integer> key : mixedKeys()) {
            Slot<Integer> created = this.slots.slot(key);
            assertSame(created, this.slots.find(key.dimension(), key.kind(), key.high(), key.low()));
        }

        Slot<Integer> stalled = this.slots.slot(key(0));
        Image<Integer> nothing = stalled.observe();
        assertTrue(stalled.replaceHead(nothing, new Slot.Forgotten<>(nothing)));
        assertNull(this.slots.find(0, COUNT, 0, 0));
        assertNotSame(stalled, this.slots.slot(key(0)));
    }

    /** Whoever forgets a slot may be held up before taking it out, while others already need the next one. */
    @Test
    void aStalledForgetNeitherKeepsTheKeyNorRemovesTheNextSlot() {
        SlotTable table = new SlotTable(1);
        Slot<Integer> old = new Slot<>(this.slots, key(0));
        Slot<Integer> next = new Slot<>(this.slots, key(0));
        Slot<Integer> neighbour = new Slot<>(this.slots, key(1));
        assertNull(table.putIfAbsent(old));
        assertNull(table.putIfAbsent(neighbour));
        assertSame(old, table.putIfAbsent(next));

        table.remove(old);
        assertNull(table.get(key(0)));
        assertNull(table.putIfAbsent(next));
        table.remove(old);
        assertSame(next, table.get(key(0)));
        assertSame(neighbour, table.get(key(1)));

        // The same through the slots: forgotten, but still in the table.
        Slot<Integer> stalled = this.slots.slot(key(0));
        Image<Integer> nothing = stalled.observe();
        assertTrue(stalled.replaceHead(nothing, new Slot.Forgotten<>(nothing)));
        Slot<Integer> replacement = this.slots.slot(key(0));
        assertNotSame(stalled, replacement);
        assertFalse(replacement.isForgotten());
        assertFalse(this.slots.forget(stalled));
        assertSame(replacement, this.slots.slot(key(0)));

        // And for a lookup by parts, which finds the forgotten slot first.
        nothing = replacement.observe();
        assertTrue(replacement.replaceHead(nothing, new Slot.Forgotten<>(nothing)));
        Slot<Integer> last = this.slotByParts(key(0));
        assertNotSame(replacement, last);
        assertFalse(last.isForgotten());
        assertFalse(this.slots.forget(replacement));
        assertSame(last, this.slotByParts(key(0)));
    }

    /** At each key all threads are the first to ask, half of them by its parts, in a bucket that holds the others. */
    @Test
    void threadsThatMakeTheSameSlotTogetherGetOne() {
        int threads = 4;
        List<SlotKey<Integer>> keys = mixedKeys();
        AtomicReferenceArray<Slot<Integer>> found = new AtomicReferenceArray<>(threads * keys.size());
        CyclicBarrier barrier = new CyclicBarrier(threads);
        Threads.runTogether(threads, LIMIT, thread -> {
            for (int i = 0; i < keys.size(); i++) {
                SlotKey<Integer> key = keys.get(i);
                Threads.await(barrier);
                found.set(i * threads + thread, thread % 2 == 0 ? this.slots.slot(key) : this.slotByParts(key));
            }
        });

        for (int i = 0; i < keys.size(); i++) {
            Slot<Integer> slot = this.slotByParts(keys.get(i));
            assertEquals(keys.get(i), slot.key());
            for (int thread = 0; thread < threads; thread++) {
                assertSame(slot, found.get(i * threads + thread));
            }
        }
    }

    /**
     * Each round all threads get the same slot, and one of them forgets it. Meanwhile each makes and forgets slots of
     * its own in the same bucket, next to some that always stay.
     */
    @Test
    void threadsAgreeOnASlotWhileItsBucketChanges() {
        int threads = 4;
        int rounds = 500;
        int lasting = 8;
        List<Slot<Integer>> stay = new ArrayList<>();
        for (int i = 0; i < lasting; i++) {
            stay.add(this.slots.slot(key(-1 - i)));
        }

        AtomicReferenceArray<Slot<Integer>> found = new AtomicReferenceArray<>(threads * rounds);
        AtomicInteger forgotten = new AtomicInteger();
        CyclicBarrier barrier = new CyclicBarrier(threads);
        Threads.runTogether(threads, LIMIT, thread -> {
            for (int round = 0; round < rounds; round++) {
                Threads.await(barrier);
                Slot<Integer> shared = thread % 2 == 0 ? this.slots.slot(key(0)) : this.slotByParts(key(0));
                found.set(round * threads + thread, shared);
                for (int i = 0; i < lasting; i++) {
                    assertSame(stay.get(i), this.slots.slot(key(-1 - i)));
                }

                Threads.await(barrier);
                if (this.slots.forget(shared)) {
                    forgotten.incrementAndGet();
                }
                Slot<Integer> own = this.slots.slot(key(1 + thread));
                assertSame(own, this.slots.slot(key(1 + thread)));
                assertTrue(this.slots.forget(own));
                assertNotSame(own, this.slots.slot(key(1 + thread)));
            }
        });

        assertEquals(rounds, forgotten.get());
        Set<Slot<Integer>> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int round = 0; round < rounds; round++) {
            Slot<Integer> first = found.get(round * threads);
            assertTrue(distinct.add(first), "a forgotten slot came back");
            for (int thread = 1; thread < threads; thread++) {
                assertSame(first, found.get(round * threads + thread));
            }
        }
    }

    /** Threads find, forget and replace the same few slots at any moment, without meeting in between. */
    @Test
    void forgettingWithoutPauseNeverLosesANeighbour() {
        int threads = 4;
        int rounds = 20_000;
        Slot<Integer> neighbour = this.slots.slot(key(-1));
        Threads.runTogether(threads, LIMIT, thread -> {
            for (int round = 0; round < rounds; round++) {
                SlotKey<Integer> key = key(round % 3);
                Slot<Integer> slot = thread % 2 == 0 ? this.slots.slot(key) : this.slotByParts(key);
                assertEquals(round % 3, slot.key().low());
                this.slots.forget(slot);
                assertSame(neighbour, this.slots.slot(key(-1)));
            }
        });

        for (int i = 0; i < 3; i++) {
            Slot<Integer> last = this.slots.slot(key(i));
            assertFalse(last.isForgotten());
            assertSame(last, this.slots.slot(key(i)));
        }
    }
}
