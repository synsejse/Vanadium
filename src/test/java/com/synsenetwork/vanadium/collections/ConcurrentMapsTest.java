package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMaps;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConcurrentMapsTest {
    /** Negative, zero, packed-position-looking and extreme keys. */
    private static final long[] KEYS = {-5L, 0L, 1L << 40, 0x1_0000_0001L * -2048, Long.MIN_VALUE, Long.MAX_VALUE};

    @Test
    void int2ObjectAnswersLikeFastutil() {
        ConcurrentIntObjectMap<String> map = new ConcurrentIntObjectMap<>();
        Int2ObjectOpenHashMap<String> reference = new Int2ObjectOpenHashMap<>();
        Random random = new Random(5);
        for (int i = 0; i < 2_000; i++) {
            int key = (int) KEYS[random.nextInt(KEYS.length)] + random.nextInt(3);
            String value = "v" + i;
            if (random.nextInt(3) == 0) {
                assertEquals(reference.remove(key), map.remove(key));
            } else {
                assertEquals(reference.put(key, value), map.put(key, value));
            }
            assertEquals(reference.get(key), map.get(key));
            assertEquals(reference.containsKey(key), map.containsKey(key));
            assertEquals(reference, map);
            assertEquals(Set.copyOf(reference.values()), Set.copyOf(map.values()));
        }

        int size = map.size();
        ObjectIterator<String> values = map.values().iterator();
        String removed = values.next();
        values.remove();
        assertFalse(map.values().contains(removed));
        assertEquals(size - 1, map.size());
    }

    @Test
    void long2ObjectAnswersLikeFastutil() {
        ConcurrentLongObjectMap<String> map = new ConcurrentLongObjectMap<>();
        Long2ObjectOpenHashMap<String> reference = new Long2ObjectOpenHashMap<>();
        Random random = new Random(3);
        for (int i = 0; i < 2_000; i++) {
            long key = KEYS[random.nextInt(KEYS.length)];
            String value = "v" + i;
            switch (random.nextInt(5)) {
                case 0 -> assertEquals(reference.put(key, value), map.put(key, value));
                case 1 -> assertEquals(reference.putIfAbsent(key, value), map.putIfAbsent(key, value));
                case 2 -> assertEquals(reference.remove(key), map.remove(key));
                case 3 -> {
                    BiFunction<Long, @Nullable String, String> function = (at, old) -> value + at + (old != null);
                    assertEquals(reference.compute(key, function), map.compute(key, function));
                }
                default -> assertEquals(reference.compute(key, (_, _) -> null), map.compute(key, (_, _) -> null));
            }
            assertEquals(reference.get(key), map.get(key));
            assertEquals(reference.containsKey(key), map.containsKey(key));
            assertEquals(reference, map);
            assertEquals(Set.copyOf(reference.values()), Set.copyOf(map.values()));
        }

        map.put(0L, "a");
        ObjectIterator<Long2ObjectMap.Entry<String>> entries = map.long2ObjectEntrySet().iterator();
        long removed = entries.next().getLongKey();
        entries.remove();
        assertFalse(map.containsKey(removed));
        map.clear();
        assertTrue(map.isEmpty());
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

    @Test
    void byteViewsExposeOriginalKeys() {
        Set<Long> keys = new HashSet<>();
        ConcurrentLongByteMap bytes = new ConcurrentLongByteMap();
        for (long key : KEYS) {
            keys.add(key);
            bytes.put(key, (byte) 2);
        }

        Set<Long> visited = new HashSet<>();
        Long2ByteMaps.fastForEach(bytes, entry -> visited.add(entry.getLongKey()));
        assertEquals(keys, visited);

        Set<Long> direct = new HashSet<>();
        bytes.forEach((key, value) -> {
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

    /** What vanilla's {@code SectionStorage} does with its dirty chunks. */
    @Test
    void linkedSetHoldsItsKeysInOrder() {
        ConcurrentLongSet set = new ConcurrentLongSet();
        assertTrue(set.add(100L));
        assertFalse(set.add(100L), "duplicate → false");
        assertTrue(set.contains(100L));
        assertEquals(1, set.size());
        assertTrue(set.remove(100L));
        assertFalse(set.contains(100L));
        assertTrue(set.isEmpty());

        for (long value : new long[]{5, -2, 9}) {
            set.add(value);
        }
        List<Long> visited = new ArrayList<>();
        set.forEach((LongConsumer) visited::add);
        assertEquals(List.of(-2L, 5L, 9L), visited);

        LongIterator keys = set.iterator();
        assertEquals(-2L, keys.nextLong());
        keys.remove();
        assertEquals(5L, keys.nextLong());
        assertFalse(set.contains(-2L));
        assertThrows(NullPointerException.class, () -> set.addAndMoveToFirst(3L));

        set.clear();
        assertEquals(0, set.size());
    }
}
