package com.synsenetwork.vanadium.turn;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DelayBucketsTest {
    @Test
    void everyDelayHasOneBucket() {
        assertEquals(0, DelayBuckets.of(0));
        for (int bucket = 0; bucket < DelayBuckets.COUNT; bucket++) {
            long last = DelayBuckets.last(bucket);
            assertEquals(bucket, DelayBuckets.of(last));
            if (bucket < DelayBuckets.COUNT - 1) {
                assertEquals(bucket + 1, DelayBuckets.of(last + 1));
            }
        }
        assertEquals(Long.MAX_VALUE, DelayBuckets.last(DelayBuckets.COUNT - 1));
    }

    @Test
    void theLastDelayOfABucketIsAtMostAnEighthAboveTheFirst() {
        for (int bucket = 1; bucket < DelayBuckets.COUNT; bucket++) {
            long first = DelayBuckets.last(bucket - 1) + 1;
            assertTrue(DelayBuckets.last(bucket) - first <= first / 8, "bucket " + bucket + " is too wide");
        }
    }
}
