package com.synsenetwork.vanadium.session;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link PacketOutputTest} has the races of threads that add with the turns that take. */
final class GroupQueueTest {
    @Test
    void keepsTheOrderOfAFullQueueAroundItsEnd() {
        // One place, a size that is rounded up, and several segments.
        for (int maxGroups : new int[] {1, 5, 3_000}) {
            GroupQueue queue = new GroupQueue(maxGroups);
            PacketGroup[] groups = new PacketGroup[maxGroups];
            for (int i = 0; i < maxGroups; i++) {
                groups[i] = TestPacket.group(i);
                queue.publish(queue.claim(), groups[i]);
            }

            for (int i = 0; i < maxGroups * 5; i++) {
                int oldest = i % maxGroups;
                assertSame(groups[oldest], queue.poll());
                groups[oldest] = TestPacket.group(i);
                queue.publish(queue.claim(), groups[oldest]);
            }
            for (PacketGroup group : groups) {
                assertSame(group, queue.poll());
            }
            assertNull(queue.poll());
            assertTrue(queue.isEmpty());
        }
    }

    /** At every place, so also where the queue starts over. */
    @Test
    void anEmptyPlaceHidesWhatFollowsUntilItIsFilled() {
        GroupQueue queue = new GroupQueue(3);
        PacketGroup first = TestPacket.group(1);
        PacketGroup second = TestPacket.group(2);
        for (int round = 0; round < 10; round++) {
            long firstPlace = queue.claim();
            long secondPlace = queue.claim();
            queue.publish(secondPlace, second);
            assertFalse(queue.hasNext());
            assertNull(queue.poll());
            assertFalse(queue.isEmpty());
            assertTrue(queue.isNext(firstPlace));
            assertFalse(queue.isNext(secondPlace));

            queue.publish(firstPlace, first);
            assertTrue(queue.hasNext());
            assertSame(first, queue.poll());
            assertTrue(queue.isNext(secondPlace));
            assertSame(second, queue.poll());
            assertTrue(queue.isEmpty());

            // An odd number of places in each round has the next one start elsewhere.
            queue.publish(queue.claim(), first);
            assertSame(first, queue.poll());
        }
    }

    /** The largest queue that the limits allow. Its places would take tens of megabytes at once. */
    @Test
    void theLargestQueueWorksFromItsFirstPlace() {
        GroupQueue queue = new GroupQueue(PacketOutput.MAX_PACKETS);
        PacketGroup group = TestPacket.group(1);
        assertNull(queue.poll());
        assertEquals(0, queue.claim());
        queue.publish(0, group);
        assertSame(group, queue.poll());
        assertTrue(queue.isEmpty());
    }
}
