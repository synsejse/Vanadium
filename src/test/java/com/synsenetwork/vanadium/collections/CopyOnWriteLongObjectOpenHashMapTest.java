package com.synsenetwork.vanadium.collections;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The copy-on-write map's own behaviour: clones are independent snapshots that share untouched shards, and a published
 * clone reads consistently while its source keeps changing. Parity of vanilla's light storages using the map is
 * {@link LightSnapshotParityTest}'s.
 */
final class CopyOnWriteLongObjectOpenHashMapTest {
    private static final Field SHARD_TABLE = Reflection.field(CopyOnWriteLongObjectOpenHashMap.class, "shards");

    /** A section's x and z lie between this and its negative, the upper end exclusive. */
    private static final int HORIZONTAL_LIMIT = 1 << 21;

    /** The same for its y. */
    private static final int VERTICAL_LIMIT = 1 << 19;

    /** A clone, and a copy that fastutil's map made at the same moment. */
    private record Snapshot(Long2ObjectOpenHashMap<String> copy, Long2ObjectOpenHashMap<String> expected) {
    }

    /** A clone, and what the writer's plain map held when it was made. */
    private record Published(Long2ObjectOpenHashMap<Long> map, int size, long sum) {
    }

    @Test
    void clonesAreIndependentSnapshots() {
        SplittableRandom random = new SplittableRandom(42);
        CopyOnWriteLongObjectOpenHashMap<String> map = new CopyOnWriteLongObjectOpenHashMap<>();
        Long2ObjectOpenHashMap<String> reference = new Long2ObjectOpenHashMap<>();
        List<Snapshot> snapshots = new ArrayList<>();
        for (int step = 0; step < 4_000; step++) {
            long key = randomKey(random);
            switch (random.nextInt(10)) {
                case 0, 1, 2, 3, 4, 5 -> assertEquals(reference.put(key, "v" + step), map.put(key, "v" + step));
                case 6, 7 -> assertEquals(reference.remove(key), map.remove(key));
                case 8 -> snapshots.add(new Snapshot(map.clone(), reference.clone()));
                default -> {
                    // Writes to a clone must not reach its source or older snapshots.
                    CopyOnWriteLongObjectOpenHashMap<String> clone = map.clone();
                    clone.put(key, "clone");
                    clone.remove(randomKey(random));
                    assertSameEntries(reference, map);
                }
            }
        }

        assertSameEntries(reference, map);
        for (Snapshot snapshot : snapshots) {
            assertSameEntries(snapshot.expected(), snapshot.copy());
        }
    }

    private static void assertSameEntries(Long2ObjectOpenHashMap<String> expected, Long2ObjectOpenHashMap<String> map) {
        assertEquals(expected.size(), map.size());
        for (Long2ObjectMap.Entry<String> entry : expected.long2ObjectEntrySet()) {
            assertTrue(map.containsKey(entry.getLongKey()));
            assertEquals(entry.getValue(), map.get(entry.getLongKey()));
        }
    }

    private static long randomKey(SplittableRandom random) {
        if (random.nextInt(4) == 0) {
            return random.nextLong();
        }

        return SectionPos.asLong(random.nextInt(-12, 12), random.nextInt(-5, 5), random.nextInt(-12, 12));
    }

    /** What vanilla doesn't call must not find the map empty: fastutil implements it on a table that isn't used. */
    @Test
    void otherMethodsFail() {
        CopyOnWriteLongObjectOpenHashMap<String> map = new CopyOnWriteLongObjectOpenHashMap<>();
        long section = SectionPos.asLong(1, 2, 3);
        map.put(0L, "a");
        map.put(section, "b");
        for (long key : new long[]{0L, section, 99L}) {
            assertFails(() -> map.getOrDefault(key, "x"));
            assertFails(() -> map.putIfAbsent(key, "x"));
            assertFails(() -> map.remove(key, "a"));
            assertFails(() -> map.replace(key, "x"));
            assertFails(() -> map.computeIfAbsent(key, (LongFunction<String>) _ -> "x"));
            assertFails(() -> map.compute(key, (_, _) -> "x"));
            assertFails(() -> map.merge(key, "x", (_, _) -> "x"));
        }

        assertFails(() -> map.containsValue("a"));
        assertFails(() -> map.values().iterator().next().length());
        assertFails(() -> map.keySet().iterator().nextLong());
        assertFails(() -> map.long2ObjectEntrySet().iterator().next().getValue());
        assertFails(map::clear);
    }

    private static void assertFails(Executable call) {
        assertThrows(NullPointerException.class, call);
    }

    @Test
    void cloneSharesUntouchedShards() {
        CopyOnWriteLongObjectOpenHashMap<String> map = new CopyOnWriteLongObjectOpenHashMap<>();
        for (int x = -40; x <= 40; x++) {
            for (int z = -40; z <= 40; z++) {
                for (int y = -4; y <= 19; y++) {
                    map.put(SectionPos.asLong(x, y, z), "a");
                }
            }
        }
        CopyOnWriteLongObjectOpenHashMap<String> clone = map.clone();
        assertEquals(0, copiedShards(map, clone));
        map.put(SectionPos.asLong(5, 3, -7), "b");
        assertEquals(1, copiedShards(map, clone), "one write copied one shard");
        map.put(SectionPos.asLong(6, 0, -6), "b");
        assertEquals(1, copiedShards(map, clone), "a written shard is copied once per clone");
        map.remove(SectionPos.asLong(1000, 0, 1000));
        assertEquals(1, copiedShards(map, clone), "a remove that misses copies nothing");
        assertEquals("a", clone.get(SectionPos.asLong(5, 3, -7)));
    }

    /** Shard slots that no longer hold the same map in both. */
    private static int copiedShards(Long2ObjectMap<?> map, Long2ObjectMap<?> clone) {
        Object[] left = Reflection.get(SHARD_TABLE, map);
        Object[] right = Reflection.get(SHARD_TABLE, clone);
        assertEquals(left.length, right.length);
        int copied = 0;
        for (int i = 0; i < left.length; i++) {
            if (left[i] != right[i]) {
                copied++;
            }
        }
        return copied;
    }

    @Test
    void columnCellsKeepLightUpdatesLocal() {
        SplittableRandom random = new SplittableRandom(7);
        List<Integer> horizontal = new ArrayList<>(List.of(-HORIZONTAL_LIMIT, -HORIZONTAL_LIMIT + 1, -5, -4, -1, 0, 1,
                3, 4, HORIZONTAL_LIMIT - 2, HORIZONTAL_LIMIT - 1));
        for (int i = 0; i < 200; i++) {
            horizontal.add(random.nextInt(-HORIZONTAL_LIMIT, HORIZONTAL_LIMIT));
        }

        for (int x : horizontal) {
            int z = horizontal.get(random.nextInt(horizontal.size()));
            int y = random.nextInt(-VERTICAL_LIMIT, VERTICAL_LIMIT);
            String position = "(" + x + ", " + y + ", " + z + ")";
            long key = SectionPos.asLong(x, y, z);
            assertEquals(SectionPos.x(key) >> 2, Math.floorDiv(x, 4));
            int column = CopyOnWriteLongObjectOpenHashMap.shardIndex(SectionPos.asLong(x, 0, z));
            assertEquals(column, CopyOnWriteLongObjectOpenHashMap.shardIndex(key),
                    "a column stays in one shard " + position);

            Set<Integer> neighbourhood = new HashSet<>();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        neighbourhood.add(
                                CopyOnWriteLongObjectOpenHashMap.shardIndex(SectionPos.offset(key, dx, dy, dz)));
                    }
                }
            }
            assertTrue(neighbourhood.size() <= 4, position + " touches " + neighbourhood.size() + " shards");
        }

        for (long key : new long[]{Long.MIN_VALUE, Long.MAX_VALUE, 0L, -1L, SectionPos.asLong(-1, -1, -1)}) {
            int shard = CopyOnWriteLongObjectOpenHashMap.shardIndex(key);
            assertTrue(shard >= 0 && shard < CopyOnWriteLongObjectOpenHashMap.SHARDS);
        }
    }

    /**
     * The light thread's pattern: one writer mutates the map and publishes clones; readers check every published clone
     * against the fingerprint the writer computed from a plain map at the same moment.
     */
    @Test
    void publishedClonesReadConsistentlyWhileTheSourceChanges() {
        long[] keys = new long[4_096];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = SectionPos.asLong(i % 16 - 8, i / 256 - 8, i / 16 % 16 - 8);
        }

        CopyOnWriteLongObjectOpenHashMap<Long> map = new CopyOnWriteLongObjectOpenHashMap<>();
        AtomicReference<Published> published = new AtomicReference<>(new Published(map.clone(), 0, 0));
        AtomicBoolean done = new AtomicBoolean();
        Threads.runTogether(4, Duration.ofSeconds(30), thread -> {
            if (thread == 0) {
                try {
                    publishClones(keys, map, published);
                } finally {
                    done.set(true);
                }
                return;
            }

            do {
                assertConsistent(keys, published.get());
            } while (!done.get());
        });
    }

    private static void publishClones(long[] keys, CopyOnWriteLongObjectOpenHashMap<Long> map,
                                      AtomicReference<Published> published) {
        SplittableRandom random = new SplittableRandom(3);
        Long2ObjectOpenHashMap<Long> reference = new Long2ObjectOpenHashMap<>();
        long sum = 0;
        for (long batch = 1; batch <= 2_000; batch++) {
            Long value = batch;
            int writes = random.nextInt(1, 40);
            for (int i = 0; i < writes; i++) {
                long key = keys[random.nextInt(keys.length)];
                Long old;
                if (random.nextInt(4) == 0) {
                    old = reference.remove(key);
                    assertEquals(old, map.remove(key), "writer's map diverged");
                } else {
                    old = reference.put(key, value);
                    assertEquals(old, map.put(key, value), "writer's map diverged");
                    sum += value;
                }
                if (old != null) {
                    sum -= old;
                }
            }
            published.set(new Published(map.clone(), reference.size(), sum));
        }
    }

    private static void assertConsistent(long[] keys, Published published) {
        int size = 0;
        long sum = 0;
        for (long key : keys) {
            Long value = published.map().get(key);
            if (value != null) {
                size++;
                sum += value;
            }
        }
        assertEquals(published.size(), size, "entries by lookup");
        assertEquals(published.sum(), sum, "sum by lookup");
        assertEquals(published.size(), published.map().size(), "size");
    }
}
