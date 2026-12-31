package com.synsenetwork.vanadium.concurrent;

import it.unimi.dsi.fastutil.doubles.DoubleArrays;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.List;
import java.util.function.ToDoubleFunction;

/**
 * Sorting entities by distance while they move on other threads: a comparator that reads live positions can contradict
 * itself mid-sort, and the sort then throws ("Comparison method violates its general contract"). So each entity's
 * distance is read once, before the sort.
 */
public final class StableDistance {
    private static final int INITIAL_CAPACITY = 64;

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** What a thread's sorts work on. */
    private static final class Scratch {
        private Object[] items = new Object[INITIAL_CAPACITY];
        private double[] keys = new double[INITIAL_CAPACITY];

        /** Indices of the items, in the order of their keys. */
        private int[] order = new int[INITIAL_CAPACITY];

        private void ensureCapacity(int size) {
            if (this.items.length < size) {
                int capacity = Math.max(size, this.items.length * 2);
                this.items = new Object[capacity];
                this.keys = new double[capacity];
                this.order = new int[capacity];
            }
        }
    }

    private StableDistance() {
    }

    /**
     * Sorts {@code entities} by squared distance to {@code body} as
     * {@code entities.sort(Comparator.comparingDouble(body::distanceToSqr))} does, ties included, but reads the
     * position of {@code body} and of each entity once.
     */
    public static <T extends Entity> void sortByDistance(List<T> entities, Entity body) {
        Vec3 origin = body.position();
        sort(entities, entity -> origin.distanceToSqr(entity.position()));
    }

    /** @param key asked once per item; neither NaN nor -0.0, which a squared distance never is */
    @SuppressWarnings("unchecked")
    static <T> void sort(List<T> list, ToDoubleFunction<? super T> key) {
        int size = list.size();
        Scratch scratch = SCRATCH.get();
        scratch.ensureCapacity(size);
        for (int i = 0; i < size; i++) {
            T item = list.get(i);
            scratch.items[i] = item;
            scratch.keys[i] = key.applyAsDouble(item);
            scratch.order[i] = i;
        }

        DoubleArrays.quickSortIndirect(scratch.order, scratch.keys, 0, size);
        DoubleArrays.stabilize(scratch.order, scratch.keys, 0, size);
        for (int i = 0; i < size; i++) {
            list.set(i, (T) scratch.items[scratch.order[i]]);
        }
        Arrays.fill(scratch.items, 0, size, null);
    }
}
