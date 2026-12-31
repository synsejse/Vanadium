package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongComparator;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongListIterator;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import it.unimi.dsi.fastutil.longs.LongSpliterator;
import it.unimi.dsi.fastutil.longs.LongSpliterators;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.LongConsumer;

/**
 * Thread-safe stand-in for vanilla fields typed {@link LongLinkedOpenHashSet}, backed by a
 * {@link ConcurrentSkipListSet}. The superclass storage is never used, so every method that would read it is overridden
 * (including {@code forEach} and {@code spliterator}). Iteration is ascending, not insertion order;
 * {@code removeFirstLong} removes the smallest key. Range views and positional iterators are unsupported.
 */
public final class ConcurrentLongSet extends LongLinkedOpenHashSet {
    /** Forwards only. */
    private record ForwardIterator(Iterator<Long> source) implements LongListIterator {

        @Override
        public boolean hasNext() {
            return this.source.hasNext();
        }

        @Override
        public long nextLong() {
            return this.source.next();
        }

        @Override
        public void remove() {
            this.source.remove();
        }

        @Override
        public boolean hasPrevious() {
            return false;
        }

        @Override
        public long previousLong() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int nextIndex() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int previousIndex() {
            throw new UnsupportedOperationException();
        }
    }

    private final ConcurrentSkipListSet<Long> backing = new ConcurrentSkipListSet<>();

    @Override
    public boolean add(long key) {
        return this.backing.add(key);
    }

    @Override
    public boolean addAll(LongCollection keys) {
        return this.backing.addAll(keys);
    }

    @Override
    public boolean addAll(Collection<? extends Long> keys) {
        return this.backing.addAll(keys);
    }

    @Override
    public boolean addAndMoveToFirst(long key) {
        return this.backing.add(key);
    }

    @Override
    public boolean addAndMoveToLast(long key) {
        return this.backing.add(key);
    }

    @Override
    public boolean remove(long key) {
        return this.backing.remove(key);
    }

    @Override
    public boolean contains(long key) {
        return this.backing.contains(key);
    }

    @Override
    public long removeFirstLong() {
        Long first = this.backing.pollFirst();
        if (first == null) {
            throw new NoSuchElementException();
        }
        return first;
    }

    @Override
    public long removeLastLong() {
        Long last = this.backing.pollLast();
        if (last == null) {
            throw new NoSuchElementException();
        }
        return last;
    }

    @Override
    public long firstLong() {
        return this.backing.first();
    }

    @Override
    public long lastLong() {
        return this.backing.last();
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public boolean isEmpty() {
        return this.backing.isEmpty();
    }

    @Override
    public LongListIterator iterator() {
        return new ForwardIterator(this.backing.iterator());
    }

    @Override
    public LongSpliterator spliterator() {
        return LongSpliterators.asSpliterator(this.iterator(), this.backing.size(),
                Spliterator.DISTINCT | Spliterator.ORDERED | Spliterator.NONNULL);
    }

    @Override
    public void forEach(LongConsumer action) {
        for (Long key : this.backing) {
            action.accept(key);
        }
    }

    @Override
    public long[] toLongArray() {
        return this.backing.stream().mapToLong(Long::longValue).toArray();
    }

    @Override
    public long[] toArray(long[] target) {
        long[] keys = this.toLongArray();
        if (target.length < keys.length) {
            return keys;
        }

        System.arraycopy(keys, 0, target, 0, keys.length);
        return target;
    }

    @Override
    public int hashCode() {
        return this.backing.hashCode();
    }

    /** Natural ascending order, as the backing skip list uses. */
    @Override
    public @Nullable LongComparator comparator() {
        return null;
    }

    @Override
    public LongLinkedOpenHashSet clone() {
        ConcurrentLongSet copy = new ConcurrentLongSet();
        copy.backing.addAll(this.backing);
        return copy;
    }

    @Override
    public void ensureCapacity(int capacity) {
    }

    @Override
    public boolean trim() {
        return true;
    }

    @Override
    public boolean trim(int size) {
        return true;
    }

    @Override
    public LongListIterator iterator(long from) {
        throw new UnsupportedOperationException("positional iteration");
    }

    @Override
    public LongSortedSet headSet(long to) {
        throw new UnsupportedOperationException("range views");
    }

    @Override
    public LongSortedSet tailSet(long from) {
        throw new UnsupportedOperationException("range views");
    }

    @Override
    public LongSortedSet subSet(long from, long to) {
        throw new UnsupportedOperationException("range views");
    }
}
