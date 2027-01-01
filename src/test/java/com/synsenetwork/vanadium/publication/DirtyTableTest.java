package com.synsenetwork.vanadium.publication;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class DirtyTableTest {
    private static final Kind<Integer> COUNT = Kind.saved(1, "count");

    private final Slots slots = new Slots();

    private Image<Integer> image(long position, int value) {
        return new Image<>(this.slots.slot(new SlotKey<>(0, COUNT, position)), 1, value, value);
    }

    @Test
    void growingKeepsTheLatestImageOfEachKey() {
        DirtyTable table = new DirtyTable(0);
        for (int i = 0; i < 100; i++) {
            assertTrue(table.reserve(1));
            table.record(this.image(i, 1));
            table.record(this.image(i, 2));
        }
        assertTrue(table.reserve(1000));

        int[] count = new int[1];
        table.forEach(image -> {
            assertEquals(2, image.value());
            count[0]++;
        });
        assertEquals(100, count[0]);
    }

    /** A copy made for more room must not bring the images back once the cut is through with them. */
    @Test
    void releaseWinsOverGrowingAtTheSameTime() {
        int rounds = 2_000;
        int keys = 32;
        DirtyTable[] tables = new DirtyTable[rounds];
        for (int round = 0; round < rounds; round++) {
            DirtyTable table = new DirtyTable(0);
            for (int i = 0; i < keys; i++) {
                table.record(this.image(i, 1));
            }
            tables[round] = table;
        }

        CyclicBarrier barrier = new CyclicBarrier(2);
        Threads.runTogether(2, Duration.ofSeconds(30), thread -> {
            for (DirtyTable table : tables) {
                Threads.await(barrier);
                if (thread == 0) {
                    table.reserve(keys);
                } else {
                    table.release();
                }
            }
        });
        for (DirtyTable table : tables) {
            assertFalse(table.reserve(1));
            table.forEach(image -> fail(image + " is still held"));
        }
    }
}
