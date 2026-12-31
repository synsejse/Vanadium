package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.AbstractLong2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jctools.maps.NonBlockingHashMapLong;

import java.util.Iterator;
import java.util.Map;

/**
 * Thread-safe {@link Long2LongMap} over JCTools' {@link NonBlockingHashMapLong}, replacing vanilla's
 * {@code LevelTicks.nextTickForContainer} so concurrent chunk tick scheduling never contends on a level-wide monitor or
 * boxes position keys. Keys are mixed by {@link PackedPositionKeys} and decoded in views; iterator writes and removals
 * write through to the backing map.
 */
public final class ConcurrentLongLongMap extends AbstractLong2LongMap {
    private static final int EXPECTED_ENTRIES = 64;

    /** Removals reach the backing map. */
    private record EntryIterator(Iterator<Map.Entry<Long, Long>> source) implements ObjectIterator<Long2LongMap.Entry> {

        @Override
        public boolean hasNext() {
            return this.source.hasNext();
        }

        @Override
        public Long2LongMap.Entry next() {
            return new Entry(this.source.next());
        }

        @Override
        public void remove() {
            this.source.remove();
        }
    }

    /** Writes through to the backing entry. */
    private static final class Entry extends AbstractLong2LongMap.BasicEntry {
        private final Map.Entry<Long, Long> source;

        private Entry(Map.Entry<Long, Long> source) {
            super(PackedPositionKeys.unmix(source.getKey()), source.getValue().longValue());
            this.source = source;
        }

        @Override
        public long setValue(long value) {
            long previous = this.value;
            this.value = value;
            this.source.setValue(value);
            return previous;
        }
    }

    private final NonBlockingHashMapLong<Long> backing = BackingMaps.forEntries(EXPECTED_ENTRIES);

    private final ObjectSet<Long2LongMap.Entry> entries = new AbstractObjectSet<>() {
        @Override
        public ObjectIterator<Long2LongMap.Entry> iterator() {
            return new EntryIterator(ConcurrentLongLongMap.this.backing.entrySet().iterator());
        }

        @Override
        public int size() {
            return ConcurrentLongLongMap.this.backing.size();
        }
    };

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public boolean isEmpty() {
        return this.backing.isEmpty();
    }

    @Override
    public long get(long key) {
        Long value = this.backing.get(PackedPositionKeys.mix(key));
        return value != null ? value : this.defRetValue;
    }

    @Override
    public boolean containsKey(long key) {
        return this.backing.containsKey(PackedPositionKeys.mix(key));
    }

    @Override
    public boolean containsValue(long value) {
        return this.backing.containsValue(value);
    }

    @Override
    public long put(long key, long value) {
        Long previous = this.backing.put(PackedPositionKeys.mix(key), Long.valueOf(value));
        return previous != null ? previous : this.defRetValue;
    }

    @Override
    public long remove(long key) {
        Long previous = this.backing.remove(PackedPositionKeys.mix(key));
        return previous != null ? previous : this.defRetValue;
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    @Override
    public ObjectSet<Long2LongMap.Entry> long2LongEntrySet() {
        return this.entries;
    }
}
