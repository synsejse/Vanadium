package com.synsenetwork.vanadium.generation;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(60)
final class FirstPublishedTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** All have the same hash, and so the same place in the map. */
    private record Key(int number) {
        @Override
        public int hashCode() {
            return 1;
        }
    }

    private final FirstPublished<Key, Object> values = new FirstPublished<>();

    private static Object unexpected(Object key) {
        throw new AssertionError("made again: " + key);
    }

    /** No thread passes the barrier before all are making the value, so none may hold up another there. */
    @Test
    void allThatMissTogetherGetTheSameValue() {
        int threads = 4;
        CyclicBarrier making = new CyclicBarrier(threads);
        Object[] results = new Object[threads];
        Threads.runTogether(threads, LIMIT, index ->
                results[index] = this.values.computeIfAbsent(new Key(0), key -> {
                    Threads.await(making);
                    return new Object();
                }));

        for (Object result : results) {
            assertSame(this.values.get(new Key(0)), result);
        }
    }

    /** {@code ConcurrentHashMap} would hold the place of all these keys while it makes one of them. */
    @Test
    void aLookupPassesOneThatIsBeingMadeInTheSamePlace() {
        Object first = new Object();
        Object second = new Object();
        Object third = new Object();
        this.values.computeIfAbsent(new Key(1), key -> first);

        this.values.computeIfAbsent(new Key(2), key -> {
            Threads.runTogether(1, LIMIT, index -> {
                assertSame(first, this.values.computeIfAbsent(new Key(1), FirstPublishedTest::unexpected));
                this.values.computeIfAbsent(new Key(3), missing -> third);
            });
            return second;
        });
        assertSame(first, this.values.get(new Key(1)));
        assertSame(second, this.values.get(new Key(2)));
        assertSame(third, this.values.get(new Key(3)));
    }

    /** As a density function does that is compiled for another one. */
    @Test
    void makingAValueMayMakeOthersInTheSamePlace() {
        assertEquals(10, this.sumUpTo(new Key(4)));
        assertEquals(6, this.values.computeIfAbsent(new Key(3), FirstPublishedTest::unexpected));
    }

    private int sumUpTo(Key key) {
        return key.number == 0 ? 0 : (int) this.values.computeIfAbsent(key,
                made -> made.number + this.sumUpTo(new Key(made.number - 1)));
    }

    /** The threads add different keys to one place at the same time, and the chain keeps every one. */
    @Test
    void keysAddedTogetherInTheSamePlaceAllStay() {
        int threads = 4;
        int keys = 200;
        Object[] added = new Object[threads * keys];
        CyclicBarrier adding = new CyclicBarrier(threads);
        Threads.runTogether(threads, LIMIT, index -> {
            for (int i = 0; i < keys; i++) {
                int number = i * threads + index;
                added[number] = this.values.computeIfAbsent(new Key(number), key -> {
                    Threads.await(adding);
                    return new Object();
                });
            }
        });

        for (int number = 0; number < added.length; number++) {
            assertSame(added[number], this.values.get(new Key(number)));
        }
    }

    /** A data pack can define more than there are buckets. Negative hashes have a place, too. */
    @Test
    void holdsMoreKeysThanBuckets() {
        FirstPublished<Integer, String> names = new FirstPublished<>();
        for (int key = -2000; key < 2000; key++) {
            names.computeIfAbsent(key, String::valueOf);
        }

        for (int key = -2000; key < 2000; key++) {
            assertEquals(String.valueOf(key), names.get(key));
        }
        assertNull(names.get(2000));
    }

    @Test
    void whatFailsLeavesNothing() {
        assertThrows(IllegalStateException.class, () -> this.values.computeIfAbsent(new Key(0), key -> {
            throw new IllegalStateException("no value");
        }));
        assertThrows(NullPointerException.class, () -> this.values.computeIfAbsent(new Key(0), key -> null));
        assertNull(this.values.get(new Key(0)));
    }

    /** Rather than being empty for whoever uses vanilla's map in a way that this one doesn't have. */
    @Test
    void whatItDoesNotHaveFails() {
        assertThrows(UnsupportedOperationException.class, this.values::size);
        assertThrows(UnsupportedOperationException.class, () -> this.values.containsKey(new Key(0)));
        assertThrows(UnsupportedOperationException.class, () -> this.values.put(new Key(0), new Object()));
        assertThrows(UnsupportedOperationException.class, this.values::clear);
    }
}
