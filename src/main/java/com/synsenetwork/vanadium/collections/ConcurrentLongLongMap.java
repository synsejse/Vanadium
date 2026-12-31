package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.AbstractLong2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.objects.ObjectSet;

import java.util.Map;

/**
 * Thread-safe {@link Long2LongMap}, replacing vanilla's {@code LevelTicks.nextTickForContainer} so concurrent chunk
 * tick scheduling never contends on a level-wide monitor or boxes position keys.
 */
public final class ConcurrentLongLongMap extends AbstractLong2LongMap {
    private static final int EXPECTED_ENTRIES = 64;

    /** Writes through to the backing entry. */
    private static final class Entry extends BasicEntry {
        private final Map.Entry<Long, Long> source;

        private Entry(Map.Entry<Long, Long> source) {
            super(HashCommon.invMix(source.getKey()), source.getValue().longValue());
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

    private final BackingMap<Long> backing = new BackingMap<>(EXPECTED_ENTRIES);
    private final ObjectSet<Long2LongMap.Entry> entries = this.backing.entriesAs(Entry::new);

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public long get(long key) {
        Long value = this.backing.get(HashCommon.mix(key));
        return value != null ? value : this.defRetValue;
    }

    @Override
    public long put(long key, long value) {
        Long previous = this.backing.put(HashCommon.mix(key), Long.valueOf(value));
        return previous != null ? previous : this.defRetValue;
    }

    @Override
    public long remove(long key) {
        Long previous = this.backing.remove(HashCommon.mix(key));
        return previous != null ? previous : this.defRetValue;
    }

    @Override
    public ObjectSet<Long2LongMap.Entry> long2LongEntrySet() {
        return this.entries;
    }
}
