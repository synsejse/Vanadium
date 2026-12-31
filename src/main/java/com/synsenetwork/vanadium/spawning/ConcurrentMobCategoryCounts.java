package com.synsenetwork.vanadium.spawning;

import it.unimi.dsi.fastutil.objects.AbstractObject2IntMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import net.minecraft.world.entity.MobCategory;

import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.IntBinaryOperator;

/**
 * Lock-free {@code Object2IntMap<MobCategory>} over an {@link AtomicIntegerArray}. It replaces the hash map inside
 * {@code LocalMobCapCalculator.MobCounts}, so that spawning workers can check and update the mob caps of a player
 * without a shared monitor and without boxing. A category whose count is 0 is not in the map.
 */
public final class ConcurrentMobCategoryCounts extends AbstractObject2IntMap<MobCategory> {
    private static final MobCategory[] CATEGORIES = MobCategory.values();

    /** Live view of the categories that have a count, in their enum's order. */
    private final class EntrySet extends AbstractObjectSet<Object2IntMap.Entry<MobCategory>> {
        @Override
        public ObjectIterator<Object2IntMap.Entry<MobCategory>> iterator() {
            return new EntryIterator();
        }

        @Override
        public int size() {
            return ConcurrentMobCategoryCounts.this.size();
        }
    }

    /** Skips the categories without a count. */
    private final class EntryIterator implements ObjectIterator<Object2IntMap.Entry<MobCategory>> {
        private int next = this.firstCounted(0);
        private int last = -1;

        /** The first category from {@code ordinal} on that has a count, or the number of categories. */
        private int firstCounted(int ordinal) {
            int category = ordinal;
            while (category < CATEGORIES.length && ConcurrentMobCategoryCounts.this.counts.get(category) == 0) {
                category++;
            }
            return category;
        }

        @Override
        public boolean hasNext() {
            return this.next < CATEGORIES.length;
        }

        @Override
        public Object2IntMap.Entry<MobCategory> next() {
            if (!this.hasNext()) {
                throw new NoSuchElementException();
            }

            this.last = this.next;
            this.next = this.firstCounted(this.last + 1);
            return new BasicEntry<>(CATEGORIES[this.last], ConcurrentMobCategoryCounts.this.counts.get(this.last));
        }

        @Override
        public void remove() {
            if (this.last < 0) {
                throw new IllegalStateException("remove() before next()");
            }

            ConcurrentMobCategoryCounts.this.counts.set(this.last, 0);
            this.last = -1;
        }
    }

    private final AtomicIntegerArray counts = new AtomicIntegerArray(CATEGORIES.length);

    /** Counts one more and returns how many there are now. */
    public int increment(MobCategory category) {
        return this.counts.incrementAndGet(category.ordinal());
    }

    @Override
    public int getInt(Object key) {
        return this.getOrDefault(key, this.defRetValue);
    }

    @Override
    public int getOrDefault(Object key, int defaultValue) {
        return key instanceof MobCategory category
                ? orDefault(this.counts.get(category.ordinal()), defaultValue) : defaultValue;
    }

    @Override
    public boolean containsKey(Object key) {
        return key instanceof MobCategory category && this.counts.get(category.ordinal()) != 0;
    }

    @Override
    public int put(MobCategory key, int value) {
        return orDefault(this.counts.getAndSet(key.ordinal(), value), this.defRetValue);
    }

    @Override
    public int removeInt(Object key) {
        return key instanceof MobCategory category ? this.put(category, 0) : this.defRetValue;
    }

    @Override
    public int mergeInt(MobCategory key, int value, IntBinaryOperator remappingFunction) {
        while (true) {
            int current = this.counts.get(key.ordinal());
            int next = current == 0 ? value : remappingFunction.applyAsInt(current, value);
            if (this.counts.compareAndSet(key.ordinal(), current, next)) {
                return next;
            }
        }
    }

    @Override
    public int size() {
        int size = 0;
        for (int category = 0; category < CATEGORIES.length; category++) {
            if (this.counts.get(category) != 0) {
                size++;
            }
        }
        return size;
    }

    @Override
    public void clear() {
        for (int category = 0; category < CATEGORIES.length; category++) {
            this.counts.set(category, 0);
        }
    }

    @Override
    public ObjectSet<Object2IntMap.Entry<MobCategory>> object2IntEntrySet() {
        return new EntrySet();
    }

    private static int orDefault(int count, int defaultValue) {
        return count == 0 ? defaultValue : count;
    }
}
