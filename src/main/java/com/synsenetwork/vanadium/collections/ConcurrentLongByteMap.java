package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.AbstractLong2ByteMap;
import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.LongByteBiConsumer;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectSets;
import org.jctools.maps.NonBlockingHashMapLong;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe {@link Long2ByteMap} for packed positions. The JVM caches the boxed values. Its views are read-only.
 *
 * <p>A {@link #versioned} map counts writes that may change an entry, so a reader can cache what it derived from it:
 * read {@link #version} before deriving, and the cache is current while it still returns that value. Only for rarely
 * written maps (simulation levels): every write increments one shared counter.
 */
public final class ConcurrentLongByteMap extends AbstractLong2ByteMap {
    private static final int EXPECTED_ENTRIES = 16;

    /** The keys without boxing. */
    private final class KeySet extends AbstractLongSet {
        @Override
        public int size() {
            return ConcurrentLongByteMap.this.backing.size();
        }

        @Override
        public LongIterator iterator() {
            NonBlockingHashMapLong<Byte>.IteratorLong source = ConcurrentLongByteMap.this.backing.new IteratorLong();
            return new LongIterator() {
                @Override
                public boolean hasNext() {
                    return source.hasNext();
                }

                @Override
                public long nextLong() {
                    return HashCommon.invMix(source.nextLong());
                }
            };
        }
    }

    private final BackingMap<Byte> backing = new BackingMap<>(EXPECTED_ENTRIES);

    /** Null when the map is not versioned. */
    private final @Nullable AtomicLong writes;

    private final LongSet keys = new KeySet();

    private final ObjectSet<Long2ByteMap.Entry> entries = ObjectSets.unmodifiable(this.backing.entriesAs(
            entry -> new BasicEntry(HashCommon.invMix(entry.getKey()), entry.getValue().byteValue())));

    public ConcurrentLongByteMap() {
        this(null);
    }

    private ConcurrentLongByteMap(@Nullable AtomicLong writes) {
        this.writes = writes;
    }

    public static ConcurrentLongByteMap versioned() {
        return new ConcurrentLongByteMap(new AtomicLong());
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
    public byte get(long key) {
        Byte value = this.backing.get(HashCommon.mix(key));
        return value != null ? value : this.defRetValue;
    }

    @Override
    public boolean containsKey(long key) {
        return this.backing.containsKey(HashCommon.mix(key));
    }

    @Override
    public byte put(long key, byte value) {
        Byte previous = this.backing.put(HashCommon.mix(key), Byte.valueOf(value));
        if (previous == null || previous != value) {
            this.changed();
        }
        return previous != null ? previous : this.defRetValue;
    }

    @Override
    public byte remove(long key) {
        Byte previous = this.backing.remove(HashCommon.mix(key));
        if (previous == null) {
            return this.defRetValue;
        }

        this.changed();
        return previous;
    }

    @Override
    public void forEach(LongByteBiConsumer consumer) {
        NonBlockingHashMapLong<Byte>.IteratorLong keys = this.backing.new IteratorLong();
        while (keys.hasNext()) {
            long key = keys.nextLong();
            Byte value = this.backing.get(key);
            if (value != null) {
                consumer.accept(HashCommon.invMix(key), value.byteValue());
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
