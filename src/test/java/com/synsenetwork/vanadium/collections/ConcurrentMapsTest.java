package com.synsenetwork.vanadium.collections;

import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMaps;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class ConcurrentMapsTest {
    @Test
    void int2ObjectPutGetRemoveAndDefaults() {
        ConcurrentIntObjectMap<String> map = new ConcurrentIntObjectMap<>();
        assertNull(map.put(1, "a"), "first put: key absent → default (null)");
        assertEquals("a", map.put(1, "b"), "second put: key present → old value");
        assertEquals("b", map.get(1));
        assertTrue(map.containsKey(1));
        assertEquals("b", map.remove(1));
        assertEquals(0, map.size());
        map.defaultReturnValue("MISSING");
        assertEquals("MISSING", map.get(99));
        assertEquals("MISSING", map.put(5, "x"));
        assertEquals("MISSING", map.remove(99));
    }

    @Test
    void long2LongPutGetRemoveDefaultsAndEntryViews() {
        ConcurrentLongLongMap map = new ConcurrentLongLongMap();
        map.defaultReturnValue(Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, map.get(1L));
        assertEquals(Long.MAX_VALUE, map.put(1L, 42L));
        assertEquals(42L, map.put(1L, 99L));
        assertEquals(99L, map.get(1L));
        assertTrue(map.containsKey(1L));
        for (long key : new long[]{-5L, 0L, 1L << 40, Long.MIN_VALUE}) {
            map.put(key, key ^ 123L);
        }

        ObjectIterator<Long2LongMap.Entry> entries = map.long2LongEntrySet().iterator();
        while (entries.hasNext()) {
            Long2LongMap.Entry entry = entries.next();
            if (entry.getLongKey() == 1L) {
                entry.setValue(777L);
            }
            if (entry.getLongKey() == 0L) {
                entries.remove();
            }
        }
        assertEquals(777L, map.get(1L));
        assertFalse(map.containsKey(0L));
        assertEquals(Long.MAX_VALUE, map.remove(0L));
        assertEquals(4, map.size());
        map.clear();
        assertTrue(map.isEmpty());
    }

    @Test
    void long2BytePutGetRemoveAndDefaults() {
        ConcurrentLongByteMap map = new ConcurrentLongByteMap();
        assertEquals(0, map.put(1L, (byte) 5));
        assertEquals(5, map.put(1L, (byte) 9));
        assertEquals(9, map.get(1L));
        map.defaultReturnValue((byte) -1);
        assertEquals(-1, map.get(77L));
        map.put(77L, (byte) 3);
        assertEquals(3, map.remove(77L));
        assertEquals(-1, map.remove(77L));
    }

    /**
     * Long-object maps share {@link LongObjectMapContractTest}'s views; the byte map's primitive iteration is its own.
     */
    @Test
    void byteViewsExposeOriginalKeys() {
        Set<Long> keys = Set.of(-5L, 0L, 1L << 40, Long.MIN_VALUE, Long.MAX_VALUE);
        ConcurrentLongByteMap bytes = new ConcurrentLongByteMap();
        for (long key : keys) {
            bytes.put(key, (byte) 2);
        }

        Set<Long> visited = new HashSet<>();
        Long2ByteMaps.fastForEach(bytes, entry -> visited.add(entry.getLongKey()));
        assertEquals(keys, visited);

        Set<Long> direct = new HashSet<>();
        bytes.forEachEntry((key, value) -> {
            assertEquals(2, value);
            direct.add(key);
        });
        assertEquals(keys, direct);
    }

    @Test
    void long2ByteMatchesFastutilUnderChurn() {
        Random random = new Random(7);
        ConcurrentLongByteMap map = new ConcurrentLongByteMap();
        Long2ByteOpenHashMap reference = new Long2ByteOpenHashMap();
        map.defaultReturnValue((byte) 33);
        reference.defaultReturnValue((byte) 33);
        for (int i = 0; i < 200_000; i++) {
            // Negative and packed-looking keys.
            long key = random.nextInt(4096) * 0x1_0000_0001L - 2048;
            if (random.nextInt(3) == 0) {
                assertEquals(reference.remove(key), map.remove(key));
            } else {
                byte value = (byte) random.nextInt(-128, 128);
                assertEquals(reference.put(key, value), map.put(key, value));
            }
            if (i % 997 == 0) {
                assertEquals(reference.get(key), map.get(key));
            }
        }

        assertEquals(reference.size(), map.size());
        for (Long2ByteMap.Entry entry : reference.long2ByteEntrySet()) {
            assertTrue(map.containsKey(entry.getLongKey()));
            assertEquals(entry.getByteValue(), map.get(entry.getLongKey()));
        }
        assertEquals(reference.keySet(), new HashSet<>(map.keySet()));
        map.keySet().forEach((LongConsumer) key -> assertTrue(reference.containsKey(key)));
        map.clear();
        assertEquals(0, map.size());
        assertEquals(33, map.get(1L));
    }

    @Test
    void long2ByteReadersSeeStableKeysWhileWritersChurn() throws InterruptedException {
        ConcurrentLongByteMap map = new ConcurrentLongByteMap();
        long[] stable = new long[256];
        for (int i = 0; i < stable.length; i++) {
            stable[i] = i * 31L - 4000;
            map.put(stable[i], (byte) (stable[i] & 0x3F));
        }

        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<@Nullable String> failure = new AtomicReference<>();
        List<Thread> readers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            readers.add(Thread.ofPlatform().start(() -> {
                while (!stop.get()) {
                    for (long key : stable) {
                        if (map.get(key) != (byte) (key & 0x3F)) {
                            failure.compareAndSet(null, "lost " + key);
                        }
                    }
                }
            }));
        }

        // Churn other keys through growth, tombstones and rebuilds.
        for (int round = 0; round < 50; round++) {
            for (int i = 0; i < 2000; i++) {
                long key = 1_000_000L + i;
                if (round % 2 == 0) {
                    map.put(key, (byte) 1);
                } else {
                    map.remove(key);
                }
            }
        }
        stop.set(true);
        for (Thread reader : readers) {
            reader.join(5000);
        }
        assertNull(failure.get());
        assertEquals(stable.length, map.size());
    }

    @Test
    void intComputationsPreserveFastutilDefaultReturnValues() {
        List<Int2ObjectMap<String>> maps = List.of(new ConcurrentIntObjectMap<>(), new Int2ObjectOpenHashMap<>());
        for (Int2ObjectMap<String> map : maps) {
            map.defaultReturnValue("missing");
            assertEquals("missing", map.computeIfPresent(1, (_, _) -> fail("absent key")));
            assertEquals("missing", map.compute(1, (_, _) -> null));
            map.put(1, "value");
            assertEquals("missing", map.computeIfPresent(1, (_, _) -> null));
            assertFalse(map.containsKey(1));
            map.put(1, "value");
            assertEquals("missing", map.merge(1, "new", (_, _) -> null));
            assertFalse(map.containsKey(1));
        }
    }

    /** Vanilla's section storage relies on this: under contention the factory runs at most once per key. */
    @Test
    void computeIfAbsentIsAtomic() {
        ConcurrentLongObjectMap<String> longs = new ConcurrentLongObjectMap<>();
        ConcurrentIntObjectMap<String> ints = new ConcurrentIntObjectMap<>();
        AtomicInteger factoryCalls = new AtomicInteger();
        Queue<String> results = new ConcurrentLinkedQueue<>();
        Threads.runTogether(16, Duration.ofSeconds(10), _ -> {
            results.add(longs.computeIfAbsent(42L, key -> {
                factoryCalls.incrementAndGet();
                return "v" + key;
            }));
            ints.computeIfAbsent(7, key -> {
                factoryCalls.incrementAndGet();
                return "v" + key;
            });
        });
        assertEquals(2, factoryCalls.get(), "a mapping function ran more than once → not atomic");
        assertEquals("v42", longs.get(42L));
        assertEquals("v7", ints.get(7));
        assertTrue(results.stream().allMatch("v42"::equals), "all callers must see the same value");
    }

    /**
     * Equal but distinct instances must satisfy {@code remove(k, v)} and {@code replace(k, old, new)}, and an expected
     * null returns false.
     */
    @Test
    void long2ObjectConditionalRemoveAndReplaceUseValueEquality() {
        ConcurrentLongObjectMap<String> longs = new ConcurrentLongObjectMap<>();
        // Include 0L and the key whose mixed value is 0L (which exercises JCTools's _val_1 special slot).
        for (long key : new long[]{0L, PackedPositionKeys.unmix(0L), -5L, Long.MAX_VALUE}) {
            // Each concatenation makes an instance of its own.
            String stored = "val" + key;
            String equalCopy = "val" + key;
            String next = "next" + key;
            String nextCopy = "next" + key;
            longs.put(key, stored);
            assertFalse(longs.remove(key, null));
            assertFalse(longs.replace(key, "wrong", next));
            assertTrue(longs.replace(key, equalCopy, next), "replace failed for equal non-identical value at " + key);
            assertEquals(next, longs.get(key));
            assertTrue(longs.remove(key, nextCopy), "remove failed for equal non-identical value at " + key);
            assertFalse(longs.containsKey(key));
        }

        ConcurrentIntObjectMap<String> ints = new ConcurrentIntObjectMap<>();
        for (int key : new int[]{0, -1, 42, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            String stored = "iv" + key;
            String equalCopy = "iv" + key;
            String next = "in" + key;
            String nextCopy = "in" + key;
            ints.put(key, stored);
            assertFalse(ints.remove(key, null));
            assertTrue(ints.replace(key, equalCopy, next), "int replace failed at " + key);
            assertEquals(next, ints.get(key));
            assertTrue(ints.remove(key, nextCopy), "int remove failed at " + key);
            assertFalse(ints.containsKey(key));
        }
    }

    @Test
    void linkedSetBasicsAndSnapshotClone() {
        ConcurrentLongSet set = new ConcurrentLongSet();
        assertTrue(set.add(100L));
        assertFalse(set.add(100L), "duplicate → false");
        assertTrue(set.contains(100L));
        assertEquals(1, set.size());
        assertTrue(set.remove(100L));
        assertFalse(set.contains(100L));
        for (long value : new long[]{3, 1, 2}) {
            set.add(value);
        }
        assertArrayEquals(new long[]{1, 2, 3}, set.toLongArray(), "ascending order");
        LongLinkedOpenHashSet copy = set.clone();
        set.add(4L);
        assertEquals(3, copy.size(), "clone is a snapshot, not a live view");
        assertEquals(1L, set.removeFirstLong());
        assertEquals(4L, set.removeLastLong());
    }

    /**
     * Vanilla's {@code SectionStorage.flushAll} saves dirty POI chunks with {@code forEach}, then clears the set.
     * Methods the superclass implements over its own (unused) storage must see the concurrent contents.
     */
    @Test
    void linkedSetForEachAndSpliteratorSeeBackingContents() {
        ConcurrentLongSet set = new ConcurrentLongSet();
        for (long value : new long[]{5, -2, 9}) {
            set.add(value);
        }
        List<Long> visited = new ArrayList<>();
        set.forEach((LongConsumer) visited::add);
        assertEquals(List.of(-2L, 5L, 9L), visited);
        List<Long> streamed = new ArrayList<>();
        set.spliterator().forEachRemaining((LongConsumer) streamed::add);
        assertEquals(List.of(-2L, 5L, 9L), streamed);
        assertEquals(12L, set.longStream().sum());
    }
}
