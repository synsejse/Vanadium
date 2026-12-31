package com.synsenetwork.vanadium.navigation;

import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.PathType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

final class PathTypeSlotsTest {
    private static final PathType[] TYPES = PathType.values();

    @Test
    void storesEveryTypeForPositionsOnBothSidesOfZero() {
        PathTypeSlots slots = new PathTypeSlots();
        List<Long> keys = new ArrayList<>(List.of(BlockPos.asLong(0, 0, 0), BlockPos.asLong(-1, -64, -1),
                BlockPos.asLong(30_000_000, 2047, -30_000_000), BlockPos.asLong(-30_000_000, -2048, 30_000_000)));
        SplittableRandom random = new SplittableRandom(3);
        for (int i = 0; i < 200; i++) {
            keys.add(randomKey(random, 5000));
        }

        for (long key : keys) {
            for (PathType type : TYPES) {
                slots.put(key, type);
                assertSame(type, slots.get(key), "key " + key + " type " + type);
            }
        }
        assertNull(new PathTypeSlots().get(BlockPos.ZERO.asLong()), "an empty slot is a miss, also for key 0");
    }

    private static long randomKey(SplittableRandom random, int range) {
        return BlockPos.asLong(random.nextInt(-range, range), random.nextInt(-64, 320), random.nextInt(-range, range));
    }

    @Test
    void aSlotHoldsOneKeyAndInvalidationOnlyClearsItsOwn() {
        PathTypeSlots slots = new PathTypeSlots();
        long first = BlockPos.asLong(12, 70, -3);
        // Another position with the same slot index: the slot keeps only the latest key.
        SplittableRandom random = new SplittableRandom(9);
        long second;
        do {
            second = randomKey(random, 100_000);
        } while (second == first || slot(second) != slot(first));

        slots.put(first, PathType.WATER);
        slots.put(second, PathType.LAVA);
        assertNull(slots.get(first));
        assertSame(PathType.LAVA, slots.get(second));
        slots.invalidate(first);
        assertSame(PathType.LAVA, slots.get(second), "invalidating another key cleared the slot");
        slots.invalidate(second);
        assertNull(slots.get(second));
        // Already empty.
        slots.invalidate(second);
        assertNull(slots.get(second));
    }

    private static int slot(long key) {
        return (int) HashCommon.mix(key) & (PathTypeSlots.SIZE - 1);
    }

    /** Racing writers on a few shared slots: a reader sees each key's own type or a miss, never another key's. */
    @Test
    void concurrentReadersNeverSeeAnotherKeysType() {
        // Eight keys in each of eight slots.
        SplittableRandom random = new SplittableRandom(5);
        List<Long> keys = new ArrayList<>();
        Map<Integer, Set<Long>> keysBySlot = new HashMap<>();
        while (keys.size() < 64) {
            long key = randomKey(random, 100_000);
            if (keysBySlot.size() < 8) {
                keysBySlot.putIfAbsent(slot(key), new HashSet<>());
            }
            Set<Long> sharing = keysBySlot.get(slot(key));
            if (sharing != null && sharing.size() < 8 && sharing.add(key)) {
                keys.add(key);
            }
        }

        PathTypeSlots slots = new PathTypeSlots();
        Threads.runTogether(6, Duration.ofSeconds(60), thread -> readAndWrite(slots, keys, thread));
        for (long key : keys) {
            slots.put(key, typeOf(key));
            assertSame(typeOf(key), slots.get(key));
        }
    }

    private static void readAndWrite(PathTypeSlots slots, List<Long> keys, long seed) {
        SplittableRandom random = new SplittableRandom(seed);
        for (int i = 0; i < 200_000; i++) {
            long key = keys.get(random.nextInt(keys.size()));
            switch (random.nextInt(3)) {
                case 0 -> slots.put(key, typeOf(key));
                case 1 -> slots.invalidate(key);
                default -> {
                    PathType seen = slots.get(key);
                    if (seen != null && seen != typeOf(key)) {
                        fail("key " + key + " read " + seen + ", wrote " + typeOf(key));
                    }
                }
            }
        }
    }

    private static PathType typeOf(long key) {
        return TYPES[Math.floorMod(key, TYPES.length)];
    }
}
