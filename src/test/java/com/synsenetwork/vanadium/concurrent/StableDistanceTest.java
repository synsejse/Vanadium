package com.synsenetwork.vanadium.concurrent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntToDoubleFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class StableDistanceTest {
    /** Something to sort by its value; the id tells equal ones apart. */
    private record Item(int id, double value) {
    }

    @Test
    void sortsLikeTimSortWithTiesAndInfinities() {
        Random random = new Random(42);
        double[] special = {0.0, Double.POSITIVE_INFINITY, 1.5, 1.5, 0.0};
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
        StableDistance.sort(items, Item::value);
        assertEquals(expected, items, failure);
    }

    /** Another read could find the entity elsewhere. */
    @Test
    void readsEachKeyOnce() {
        List<Item> items = items(40, i -> 40 - i);
        List<Item> expected = List.copyOf(items.reversed());
        AtomicInteger reads = new AtomicInteger();
        StableDistance.sort(items, item -> {
            reads.incrementAndGet();
            return item.value();
        });
        assertEquals(40, reads.get());
        assertEquals(expected, items);
    }
}
