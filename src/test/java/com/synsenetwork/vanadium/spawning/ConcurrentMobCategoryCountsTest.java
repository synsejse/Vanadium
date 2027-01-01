package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.tick.TickThread;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.world.entity.MobCategory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConcurrentMobCategoryCountsTest {
    /** A worker that asks for its cache twice. */
    private static final class CacheUser extends TickThread {
        private volatile @Nullable Throwable failure;

        private CacheUser() {
            super("SpawnChargeCacheTest-Worker");
        }

        @Override
        public void run() {
            try {
                SpawnChargeCache first = SpawnChargeCache.get();
                SpawnChargeCache second = SpawnChargeCache.get();
                assertSame(first, second);
                assertNotNull(this.spawnChargeCache);
            } catch (Throwable e) {
                this.failure = e;
            }
        }
    }

    @Test
    void supportsIncrementMergeAndEntryIteration() {
        ConcurrentMobCategoryCounts counts = new ConcurrentMobCategoryCounts();
        assertEquals(0, counts.size());
        assertFalse(counts.containsKey(MobCategory.MONSTER));
        assertEquals(0, counts.getInt(MobCategory.MONSTER));

        assertEquals(1, counts.increment(MobCategory.MONSTER));
        assertEquals(2, counts.increment(MobCategory.MONSTER));
        assertEquals(1, counts.increment(MobCategory.CREATURE));
        assertEquals(2, counts.size());
        assertTrue(counts.containsKey(MobCategory.MONSTER));
        assertEquals(2, counts.getInt(MobCategory.MONSTER));
        assertEquals(1, counts.getInt(MobCategory.CREATURE));

        counts.mergeInt(MobCategory.MONSTER, 5, Integer::sum);
        counts.mergeInt(MobCategory.AMBIENT, 3, Integer::sum);
        assertEquals(7, counts.getInt(MobCategory.MONSTER));
        assertEquals(3, counts.getInt(MobCategory.AMBIENT));

        Map<MobCategory, Integer> entries = new HashMap<>();
        for (Object2IntMap.Entry<MobCategory> entry : counts.object2IntEntrySet()) {
            entries.put(entry.getKey(), entry.getIntValue());
        }
        assertEquals(Map.of(MobCategory.MONSTER, 7, MobCategory.CREATURE, 1, MobCategory.AMBIENT, 3), entries);

        assertEquals(3, counts.removeInt(MobCategory.AMBIENT));
        assertFalse(counts.containsKey(MobCategory.AMBIENT));
        assertEquals(2, counts.size());
    }

    @Test
    void handlesConcurrentIncrementsWithoutLostUpdates() {
        ConcurrentMobCategoryCounts counts = new ConcurrentMobCategoryCounts();
        int threads = 8;
        int perThread = 2_000;
        Threads.runTogether(threads, Duration.ofSeconds(30), _ -> {
            for (int i = 0; i < perThread; i++) {
                counts.increment(MobCategory.MONSTER);
                counts.mergeInt(MobCategory.CREATURE, 2, Integer::sum);
            }
        });
        assertEquals(threads * perThread, counts.getInt(MobCategory.MONSTER));
        assertEquals(threads * perThread * 2, counts.getInt(MobCategory.CREATURE));
    }

    @Test
    void cachesSpawnChargePerTickThread() throws Throwable {
        CacheUser worker = new CacheUser();
        worker.start();
        worker.join(5_000);
        if (worker.failure != null) {
            throw worker.failure;
        }
    }
}
