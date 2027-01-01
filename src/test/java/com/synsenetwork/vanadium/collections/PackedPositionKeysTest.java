package com.synsenetwork.vanadium.collections;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PackedPositionKeysTest {
    @Test
    void mixIsInvertible() {
        for (long key : new long[]{0, 1, -1, Long.MIN_VALUE, Long.MAX_VALUE}) {
            assertEquals(key, PackedPositionKeys.unmix(PackedPositionKeys.mix(key)));
        }
        SplittableRandom random = new SplittableRandom(42);
        for (int i = 0; i < 100_000; i++) {
            long key = random.nextLong();
            assertEquals(key, PackedPositionKeys.unmix(PackedPositionKeys.mix(key)));
        }
    }

    /**
     * Raw packed chunk keys hash to {@code x ^ z}; mixed keys must stay below ConcurrentHashMap's treeify threshold.
     */
    @Test
    void packedChunkKeysSpreadAcrossBins() {
        int[] bins = new int[8192];
        for (int x = -32; x < 32; x++) {
            for (int z = -32; z < 32; z++) {
                long packed = (x & 0xFFFFFFFFL) | ((z & 0xFFFFFFFFL) << 32);
                int hash = Long.hashCode(PackedPositionKeys.mix(packed));
                bins[(hash ^ (hash >>> 16)) & (bins.length - 1)]++;
            }
        }
        int fullest = Arrays.stream(bins).max().orElseThrow();
        assertTrue(fullest < 8, "packed chunk keys clustered: " + fullest);
    }
}
