package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.tick.TickThread;
import it.unimi.dsi.fastutil.objects.Reference2DoubleMap;
import it.unimi.dsi.fastutil.objects.Reference2DoubleOpenHashMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.ListIterator;
import java.util.function.ToDoubleFunction;

/**
 * Sorting entities by distance while they move on other threads: a comparator that reads live positions can contradict
 * itself mid-sort, and the sort then throws ("Comparison method violates its general contract").
 *
 * <p>{@link #sortByDistance} reads each entity's distance once, into arrays that the thread keeps, and sorts those.
 * {@link #comparator} is for a sort that is part of a stream ({@code PlayerSensor}).
 */
public final class StableDistance {
    /** Up to so many are sorted by insertion. */
    private static final int INSERTION_CUTOFF = 24;
    private static final int INITIAL_CAPACITY = 64;

    private static final Comparator<Object> UNUSED = (_, _) -> 0;
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** What one sort works on. */
    private static final class Scratch {
        private double[] keys = new double[INITIAL_CAPACITY];
        private Object[] items = new Object[INITIAL_CAPACITY];

        /** The left half of what is being merged. */
        private double[] leftKeys = new double[INITIAL_CAPACITY];
        private Object[] leftItems = new Object[INITIAL_CAPACITY];

        private int size;
        private boolean busy;

        private void begin(int capacity) {
            this.busy = true;
            if (this.keys.length < capacity) {
                int newCapacity = Math.max(capacity, this.keys.length * 2);
                this.keys = new double[newCapacity];
                this.items = new Object[newCapacity];
                this.leftKeys = new double[newCapacity];
                this.leftItems = new Object[newCapacity];
            }
        }

        private void add(Object item, double key) {
            this.keys[this.size] = key;
            this.items[this.size] = item;
            this.size++;
        }

        /** Sorts what has been added, and writes it to {@code list}, which has the same items. */
        @SuppressWarnings("unchecked")
        private <T> void sortInto(List<T> list) {
            this.sort(0, this.size);
            ListIterator<T> target = list.listIterator();
            for (int i = 0; i < this.size; i++) {
                target.next();
                target.set((T) this.items[i]);
            }
        }

        /** A stable merge sort of {@code from} until {@code to}, in {@link Double#compare}'s order. */
        private void sort(int from, int to) {
            if (to - from <= INSERTION_CUTOFF) {
                this.insertionSort(from, to);
                return;
            }

            int middle = (from + to) >>> 1;
            this.sort(from, middle);
            this.sort(middle, to);
            if (Double.compare(this.keys[middle - 1], this.keys[middle]) > 0) {
                this.merge(from, middle, to);
            }
        }

        private void insertionSort(int from, int to) {
            double[] keys = this.keys;
            Object[] items = this.items;
            for (int i = from + 1; i < to; i++) {
                double key = keys[i];
                Object item = items[i];
                int j = i;
                while (j > from && Double.compare(keys[j - 1], key) > 0) {
                    keys[j] = keys[j - 1];
                    items[j] = items[j - 1];
                    j--;
                }
                keys[j] = key;
                items[j] = item;
            }
        }

        private void merge(int from, int middle, int to) {
            double[] keys = this.keys;
            Object[] items = this.items;
            double[] leftKeys = this.leftKeys;
            Object[] leftItems = this.leftItems;
            int leftSize = middle - from;
            System.arraycopy(keys, from, leftKeys, 0, leftSize);
            System.arraycopy(items, from, leftItems, 0, leftSize);

            // Once the left half is used up, what is left of the right one is in place.
            int left = 0;
            int right = middle;
            for (int i = from; left < leftSize; i++) {
                if (right < to && Double.compare(leftKeys[left], keys[right]) > 0) {
                    keys[i] = keys[right];
                    items[i] = items[right];
                    right++;
                } else {
                    keys[i] = leftKeys[left];
                    items[i] = leftItems[left];
                    left++;
                }
            }
        }

        /** Holds on to no entity until the next sort. */
        private void end() {
            Arrays.fill(this.items, 0, this.size, null);
            if (this.size > INSERTION_CUTOFF) {
                Arrays.fill(this.leftItems, 0, this.size, null);
            }
            this.size = 0;
            this.busy = false;
        }
    }

    private StableDistance() {
    }

    /** Stands in for the comparator of a sort that {@link #sortByDistance} replaces. Nobody asks it. */
    @SuppressWarnings("unchecked")
    public static <T> Comparator<T> unused() {
        return (Comparator<T>) UNUSED;
    }

    /** Orders by squared distance to {@code body}, reading each entity's position once per sort. */
    public static <T extends Entity> Comparator<T> comparator(Entity body) {
        Reference2DoubleMap<Entity> distances = new Reference2DoubleOpenHashMap<>();
        ToDoubleFunction<Entity> measure = entity -> body.distanceToSqr(entity.position());
        return (a, b) -> Double.compare(
                distances.computeIfAbsent(a, measure), distances.computeIfAbsent(b, measure));
    }

    /**
     * Sorts {@code list} by squared distance to {@code body} as
     * {@code list.sort(Comparator.comparingDouble(body::distanceToSqr))} does, ties and {@code NaN} included, but
     * reads the position of {@code body} and of each entity once.
     */
    public static <T extends Entity> void sortByDistance(List<T> list, Entity body) {
        if (list.size() <= 1) {
            return;
        }

        Vec3 origin = body.position();
        Scratch scratch = takeScratch(list.size());
        try {
            for (T entity : list) {
                scratch.add(entity, origin.distanceToSqr(entity.position()));
            }
            scratch.sortInto(list);
        } finally {
            scratch.end();
        }
    }

    /** {@link #sortByDistance} by any key; for tests, which have no entities. */
    static <T> void sortBy(List<T> list, ToDoubleFunction<? super T> key) {
        Scratch scratch = takeScratch(list.size());
        try {
            for (T item : list) {
                scratch.add(item, key.applyAsDouble(item));
            }
            scratch.sortInto(list);
        } finally {
            scratch.end();
        }
    }

    /** This thread's arrays, or new ones for a sort within a sort. {@link Scratch#end} gives them back. */
    private static Scratch takeScratch(int capacity) {
        Scratch scratch;
        if (Thread.currentThread() instanceof TickThread worker) {
            if (worker.sortScratch == null) {
                worker.sortScratch = new Scratch();
            }
            scratch = (Scratch) worker.sortScratch;
        } else {
            scratch = SCRATCH.get();
        }

        if (scratch.busy) {
            scratch = new Scratch();
        }
        scratch.begin(capacity);
        return scratch;
    }
}
