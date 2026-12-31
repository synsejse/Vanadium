package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.AbstractLong2ByteMap;
import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jctools.maps.NonBlockingHashMapLong;
import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fastutil field adapter; JCTools owns storage, publication and resizing. Byte values are JVM-cached.
 * <p>
 * A {@link #versioned} map counts writes that may change an entry, so a reader can cache what it derived from it: read
 * {@link #version} before deriving, and the cache is current while it still returns that value. Only for rarely written
 * maps (simulation levels): every write increments one shared counter.
 */
public final class ConcurrentLongByteMap extends AbstractLong2ByteMap {
    /** For {@link #forEachEntry}. */
    public interface EntryConsumer {
        void accept(long key, byte value);
    }

    /** The keys without boxing. Removals are changes of the map. */
    private final class KeySet extends AbstractLongSet {
        @Override
        public int size() {
            return ConcurrentLongByteMap.this.backing.size();
        }

        @Override
        public boolean contains(long key) {
            return ConcurrentLongByteMap.this.backing.containsKey(key);
        }

        @Override
        public boolean remove(long key) {
            if (ConcurrentLongByteMap.this.backing.remove(key) == null) {
                return false;
            }

            ConcurrentLongByteMap.this.changed();
            return true;
        }

        @Override
        public void clear() {
            ConcurrentLongByteMap.this.clear();
        }

        @Override
        public LongIterator iterator() {
            return new KeyIterator();
        }
    }

    /** Removals are changes of the map. */
    private final class KeyIterator implements LongIterator {
        private final NonBlockingHashMapLong<Byte>.IteratorLong source =
                ConcurrentLongByteMap.this.backing.new IteratorLong();

        private long lastKey;
        private boolean hasLast;

        @Override
        public boolean hasNext() {
            return this.source.hasNext();
        }

        @Override
        public long nextLong() {
            this.lastKey = this.source.nextLong();
            this.hasLast = true;
            return this.lastKey;
        }

        @Override
        public void remove() {
            if (!this.hasLast) {
                throw new IllegalStateException("nextLong() was not called, or the key was already removed");
            }

            this.hasLast = false;
            if (ConcurrentLongByteMap.this.backing.remove(this.lastKey) != null) {
                ConcurrentLongByteMap.this.changed();
            }
        }
    }

    /** Copies of the entries. Removals are changes of the map. */
    private final class EntrySet extends AbstractObjectSet<Long2ByteMap.Entry> {
        @Override
        public int size() {
            return ConcurrentLongByteMap.this.backing.size();
        }

        @Override
        public ObjectIterator<Long2ByteMap.Entry> iterator() {
            Iterator<Map.Entry<Long, Byte>> source = ConcurrentLongByteMap.this.backing.entrySet().iterator();
            return new ObjectIterator<>() {
                @Override
                public boolean hasNext() {
                    return source.hasNext();
                }

                @Override
                public Long2ByteMap.Entry next() {
                    Map.Entry<Long, Byte> entry = source.next();
                    return new BasicEntry(entry.getKey(), entry.getValue());
                }

                @Override
                public void remove() {
                    source.remove();
                    ConcurrentLongByteMap.this.changed();
                }
            };
        }
    }

    private final NonBlockingHashMapLong<Byte> backing = new NonBlockingHashMapLong<>();

    /** Null when the map is not versioned. */
    private final @Nullable AtomicLong writes;

    private final LongSet keys = new KeySet();
    private final ObjectSet<Long2ByteMap.Entry> entries = new EntrySet();

    public ConcurrentLongByteMap() {
        this(null);
    }

    private ConcurrentLongByteMap(@Nullable AtomicLong writes) {
        this.writes = writes;
    }

    public static ConcurrentLongByteMap versioned() {
        return new ConcurrentLongByteMap(new AtomicLong());
    }

    public boolean isVersioned() {
        return this.writes != null;
    }

    /** Advances after every write that may have changed an entry; requires a {@link #versioned} map. */
    public long version() {
        if (this.writes == null) {
            throw new IllegalStateException("not a versioned map");
        }
        return this.writes.get();
    }

    private void changed() {
        if (this.writes != null) {
            this.writes.incrementAndGet();
        }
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
    public byte get(long key) {
        Byte value = this.backing.get(key);
        return value != null ? value : this.defRetValue;
    }

    @Override
    public boolean containsKey(long key) {
        return this.backing.containsKey(key);
    }

    @Override
    public boolean containsValue(byte value) {
        return this.backing.containsValue(value);
    }

    @Override
    public byte put(long key, byte value) {
        Byte previous = this.backing.put(key, Byte.valueOf(value));
        if (previous == null || previous != value) {
            this.changed();
        }
        return previous != null ? previous : this.defRetValue;
    }

    @Override
    public byte remove(long key) {
        Byte previous = this.backing.remove(key);
        if (previous == null) {
            return this.defRetValue;
        }

        this.changed();
        return previous;
    }

    @Override
    public void clear() {
        this.backing.clear();
        this.changed();
    }

    public void forEachEntry(EntryConsumer consumer) {
        NonBlockingHashMapLong<Byte>.IteratorLong keys = this.backing.new IteratorLong();
        while (keys.hasNext()) {
            long key = keys.nextLong();
            Byte value = this.backing.get(key);
            if (value != null) {
                consumer.accept(key, value);
            }
        }
    }

    @Override
    public LongSet keySet() {
        return this.keys;
    }

    @Override
    public ObjectSet<Long2ByteMap.Entry> long2ByteEntrySet() {
        return this.entries;
    }
}
