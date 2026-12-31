package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongListIterator;

import java.util.Iterator;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.LongConsumer;

/**
 * Thread-safe stand-in for vanilla fields typed {@link LongLinkedOpenHashSet}, backed by a
 * {@link ConcurrentSkipListSet}. Iteration is ascending, not insertion order.
 *
 * <p>It has the methods that vanilla calls on those fields. The superclass's own table is taken away, so that others
 * which read it fail instead of finding the set empty.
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

    public ConcurrentLongSet() {
        this.key = null;
        this.link = null;
    }

    @Override
    public boolean add(long key) {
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
    public void forEach(LongConsumer action) {
        for (Long key : this.backing) {
            action.accept(key);
        }
    }
}
