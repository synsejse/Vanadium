package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.tick.TickThread;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntToDoubleFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

final class StableDistanceTest {
    /** Something to sort by its value; the id tells equal ones apart. */
    private record Item(int id, double value) {
    }

    @Test
    void matchesTimSortStabilityAndSpecialDoublesAcrossSizes() {
        Random random = new Random(42);
        double[] special = {-0.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.5, 1.5, 0.0};
        for (int size : new int[]{0, 1, 2, 7, 24, 25, 64, 65, 257, 600}) {
            List<Item> input = items(size, i -> {
                if (i < special.length && size >= special.length) {
                    return special[i];
                }
                // Force frequent ties to verify stability.
                return i % 5 == 0 ? random.nextInt(4) : random.nextDouble(-100, 100);
            });
            assertSortsLikeTimSort(new ArrayList<>(input), "ArrayList mismatch at size " + size);
            assertSortsLikeTimSort(new LinkedList<>(input), "LinkedList mismatch at size " + size);
        }
    }

    private static List<Item> items(int count, IntToDoubleFunction value) {
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            items.add(new Item(i, value.applyAsDouble(i)));
        }
        return items;
    }

    private static void assertSortsLikeTimSort(List<Item> items, String failure) {
        List<Item> expected = new ArrayList<>(items);
        expected.sort(Comparator.comparingDouble(Item::value));
        StableDistance.sortBy(items, Item::value);
        assertEquals(expected, items, failure);
    }

    @Test
    void readsEachKeyExactlyOnceAndHandlesNestedCallsOnTickThread() throws Exception {
        FutureTask<?> checks = new FutureTask<>(StableDistanceTest::checkNestedSort, null);
        TickThread worker = new TickThread("StableDistanceTest-Worker") {
            @Override
            public void run() {
                checks.run();
            }
        };
        worker.start();
        checks.get(5, TimeUnit.SECONDS);
    }

    /** On a tick thread. */
    private static void checkNestedSort() {
        List<Item> outer = items(40, i -> 40 - i);
        List<Item> expected = List.copyOf(outer.reversed());
        AtomicInteger calls = new AtomicInteger();
        StableDistance.sortBy(outer, item -> {
            calls.incrementAndGet();
            // Trigger a nested sort while the thread's primary scratch is busy.
            if (item.id() == 20) {
                assertSortsLikeTimSort(items(30, i -> i % 7), "nested sort");
            }
            return item.value();
        });
        assertEquals(40, calls.get(), "each element's key must be read exactly once");
        assertEquals(expected, outer);
        assertNotNull(((TickThread) Thread.currentThread()).sortScratch, "TickThread should cache its sort scratch");
    }
}
