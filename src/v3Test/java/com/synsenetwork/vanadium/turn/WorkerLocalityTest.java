package com.synsenetwork.vanadium.turn;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

final class WorkerLocalityTest {
    /** @param nodes of each worker */
    private static int[] order(int worker, int... nodes) {
        WorkerLocality locality = new WorkerLocality(worker, new FakePlacement(nodes));
        int[] order = new int[nodes.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = locality.searched(i);
        }
        return order;
    }

    @Test
    void searchesItselfThenItsNodeThenTheRest() {
        assertArrayEquals(new int[] {0, 1, 2, 3, 4, 5}, order(0, 0, 0, 0, 1, 1, 1));
        assertArrayEquals(new int[] {1, 2, 0, 4, 5, 3}, order(1, 0, 0, 0, 1, 1, 1));
        assertArrayEquals(new int[] {5, 3, 4, 2, 0, 1}, order(5, 0, 0, 0, 1, 1, 1));
    }

    @Test
    void unevenNodesMissNobody() {
        assertArrayEquals(new int[] {0, 1, 2, 3, 4}, order(0, 7, 2, 2, 2, 2));
        assertArrayEquals(new int[] {3, 4, 1, 2, 0}, order(3, 7, 2, 2, 2, 2));
        assertArrayEquals(new int[] {2, 0, 3, 1}, order(2, 0, 1, 0, 1));
    }

    @Test
    void oneNodeIsSearchedLikeAPoolWithoutPlaces() {
        assertArrayEquals(new int[] {2, 3, 0, 1}, order(2, 0, 0, 0, 0));
        assertArrayEquals(new int[] {0}, order(0, 4));
    }
}
