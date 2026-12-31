package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap;
import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongObjectBiConsumer;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.LongFunction;

/**
 * Stand-in for the light engines' section maps ({@code DataLayerStorageMap.map}, typed {@link Long2ObjectOpenHashMap})
 * whose {@link #clone} shares structure. Each light batch that changed a section publishes a clone of the whole
 * updating map as the readable snapshot; vanilla's {@code clone} copied every entry, a few MB per world and batch on
 * the light thread (24% of sampled allocation in the 9ddf48f mixed bench, 2026-12-03). Here keys hash by column cell
 * into {@link #SHARDS} plain maps, a clone copies only the shard table, and either side copies a shared shard before
 * its first write to it, so a batch costs the table plus the shards it touched. Synthetic, 2026-12-03: with 260k
 * sections a vanilla clone allocated 8 MiB, this one 9 KiB plus 50-70 KiB per updated 3x3x3 neighbourhood.
 * <p> Writes are no more thread-safe than vanilla's (one writer per map, the light engine's thread). A shard reachable
 * from more than one map is never written again by any of them, so a clone published through a volatile field (or any
 * other safe publication) can be read from every thread while its source keeps changing. Shards keep the null default;
 * this map translates absent keys to its own default return value. The superclass storage is never used, so every
 * method that would read it is overridden.
 */
public final class CopyOnWriteLongObjectOpenHashMap<V> extends Long2ObjectOpenHashMap<V> {
    /** A power of two; a clone copies one table slot per shard. */
    static final int SHARDS = 1024;

    /** Cells of 4x4 section columns: a block's 3x3x3 neighbourhood of sections spans at most four cells. */
    private static final int CELL_BITS = 2;

    /**
     * {@link Long2ObjectMap}'s default methods for this map. They are written in get, containsKey, put and remove, so
     * they honour copy-on-write and the default; Java can't call them past the superclass, which overrides them.
     */
    private final class Defaults extends AbstractLong2ObjectMap<V> {
        @Override
        public @Nullable V get(long key) {
            return CopyOnWriteLongObjectOpenHashMap.this.get(key);
        }

        @Override
        public boolean containsKey(long key) {
            return CopyOnWriteLongObjectOpenHashMap.this.containsKey(key);
        }

        @Override
        public @Nullable V put(long key, V value) {
            return CopyOnWriteLongObjectOpenHashMap.this.put(key, value);
        }

        @Override
        public @Nullable V remove(long key) {
            return CopyOnWriteLongObjectOpenHashMap.this.remove(key);
        }

        @Override
        public @Nullable V defaultReturnValue() {
            return CopyOnWriteLongObjectOpenHashMap.this.defRetValue;
        }

        @Override
        public int size() {
            return CopyOnWriteLongObjectOpenHashMap.this.count;
        }

        @Override
        public ObjectSet<Long2ObjectMap.Entry<V>> long2ObjectEntrySet() {
            return CopyOnWriteLongObjectOpenHashMap.this.entries;
        }
    }

    /** Writes through to the map. */
    private final class EntrySet extends AbstractObjectSet<Long2ObjectMap.Entry<V>>
            implements Long2ObjectMap.FastEntrySet<V> {
        @Override
        public int size() {
            return CopyOnWriteLongObjectOpenHashMap.this.count;
        }

        @Override
        public ObjectIterator<Long2ObjectMap.Entry<V>> iterator() {
            return new EntryIterator();
        }

        @Override
        public ObjectIterator<Long2ObjectMap.Entry<V>> fastIterator() {
            return this.iterator();
        }

        @Override
        public boolean contains(Object element) {
            return element instanceof Long2ObjectMap.Entry<?> entry
                    && CopyOnWriteLongObjectOpenHashMap.this.containsKey(entry.getLongKey())
                    && Objects.equals(CopyOnWriteLongObjectOpenHashMap.this.get(entry.getLongKey()), entry.getValue());
        }

        @Override
        public void clear() {
            CopyOnWriteLongObjectOpenHashMap.this.clear();
        }
    }

    /** Writes through to the map. */
    private final class KeySet extends AbstractLongSet {
        @Override
        public int size() {
            return CopyOnWriteLongObjectOpenHashMap.this.count;
        }

        @Override
        public LongIterator iterator() {
            return new KeyIterator();
        }

        @Override
        public boolean contains(long key) {
            return CopyOnWriteLongObjectOpenHashMap.this.containsKey(key);
        }

        @Override
        public boolean remove(long key) {
            if (!CopyOnWriteLongObjectOpenHashMap.this.containsKey(key)) {
                return false;
            }

            CopyOnWriteLongObjectOpenHashMap.this.remove(key);
            return true;
        }

        @Override
        public void clear() {
            CopyOnWriteLongObjectOpenHashMap.this.clear();
        }
    }

    /** Writes through to the map. */
    private final class Values extends AbstractObjectCollection<V> {
        @Override
        public int size() {
            return CopyOnWriteLongObjectOpenHashMap.this.count;
        }

        @Override
        public ObjectIterator<V> iterator() {
            return new ValueIterator();
        }

        @Override
        public boolean contains(Object value) {
            return CopyOnWriteLongObjectOpenHashMap.this.containsValue(value);
        }

        @Override
        public void clear() {
            CopyOnWriteLongObjectOpenHashMap.this.clear();
        }
    }

    /**
     * Walks the shards one at a time. A shard that this map stops owning, or replaces with a copy, during the walk is
     * still walked as it was: it is never written again, and removals go to this map's current copy instead.
     */
    private abstract class ShardIterator {
        private int index = -1;

        /** The shard being walked, which may no longer be {@code shards[index]}. */
        private @Nullable Long2ObjectOpenHashMap<V> shard;
        private @Nullable ObjectIterator<Long2ObjectMap.Entry<V>> shardEntries;

        /** Where the last returned entry came from, kept apart since hasNext may move on to the next shard. */
        private int lastIndex = -1;
        private @Nullable Long2ObjectOpenHashMap<V> lastShard;
        private @Nullable ObjectIterator<Long2ObjectMap.Entry<V>> lastEntries;

        protected long lastKey;
        protected V lastValue;

        public boolean hasNext() {
            while (this.shardEntries == null || !this.shardEntries.hasNext()) {
                if (this.index + 1 >= SHARDS) {
                    return false;
                }

                this.index++;
                this.shard = CopyOnWriteLongObjectOpenHashMap.this.shards[this.index];
                this.shardEntries = this.shard != null ? this.shard.long2ObjectEntrySet().fastIterator() : null;
            }
            return true;
        }

        protected void advance() {
            if (!this.hasNext()) {
                throw new NoSuchElementException();
            }

            Long2ObjectMap.Entry<V> entry = this.shardEntries.next();
            this.lastKey = entry.getLongKey();
            this.lastValue = entry.getValue();
            this.lastIndex = this.index;
            this.lastShard = this.shard;
            this.lastEntries = this.shardEntries;
        }

        public void remove() {
            int from = this.lastIndex;
            if (from < 0) {
                throw new IllegalStateException("next() was not called, or the element was already removed");
            }

            this.lastIndex = -1;
            CopyOnWriteLongObjectOpenHashMap<V> map = CopyOnWriteLongObjectOpenHashMap.this;
            if (map.owned[from] && map.shards[from] == this.lastShard) {
                this.lastEntries.remove();
                map.count--;
            } else {
                map.remove(this.lastKey);
            }
        }
    }

    /** For {@link EntrySet}. */
    private final class EntryIterator extends ShardIterator implements ObjectIterator<Long2ObjectMap.Entry<V>> {
        @Override
        public Long2ObjectMap.Entry<V> next() {
            this.advance();
            return new Entry(this.lastKey, this.lastValue);
        }
    }

    /** For {@link KeySet}. */
    private final class KeyIterator extends ShardIterator implements LongIterator {
        @Override
        public long nextLong() {
            this.advance();
            return this.lastKey;
        }
    }

    /** For {@link Values}. */
    private final class ValueIterator extends ShardIterator implements ObjectIterator<V> {
        @Override
        public V next() {
            this.advance();
            return this.lastValue;
        }
    }

    /** Writes through to the map, which copies a shared shard first. */
    private final class Entry extends AbstractLong2ObjectMap.BasicEntry<V> {
        private Entry(long key, V value) {
            super(key, value);
        }

        @Override
        public V setValue(V value) {
            this.value = value;
            // The key is present, so put answers its previous value, not the default.
            return CopyOnWriteLongObjectOpenHashMap.this.put(this.key, value);
        }
    }

    private final @Nullable Long2ObjectOpenHashMap<V>[] shards;

    /** Shards only this map references, written in place; a clone clears it on both sides. */
    private final boolean[] owned = new boolean[SHARDS];

    private int count;

    private final Long2ObjectMap<V> defaults = new Defaults();
    private final Long2ObjectMap.FastEntrySet<V> entries = new EntrySet();
    private final LongSet keys = new KeySet();
    private final ObjectCollection<V> values = new Values();

    @SuppressWarnings("unchecked")
    public CopyOnWriteLongObjectOpenHashMap() {
        this((Long2ObjectOpenHashMap<V>[]) new Long2ObjectOpenHashMap<?>[SHARDS], 0);
    }

    private CopyOnWriteLongObjectOpenHashMap(@Nullable Long2ObjectOpenHashMap<V>[] shards, int count) {
        super(0);
        this.shards = shards;
        this.count = count;
    }

    /**
     * Packed {@code SectionPos} keys hold x in bits 42..63 and z in bits 20..41 (both signed), y in bits 0..19; the
     * arithmetic shifts floor negative coordinates. Every key, packed position or not, maps to some shard.
     */
    static int shardIndex(long key) {
        long cellX = key >> (42 + CELL_BITS);
        long cellZ = (key << 22) >> (42 + CELL_BITS);
        return (int) HashCommon.mix((cellX << 32) ^ cellZ) & (SHARDS - 1);
    }

    @Override
    public int size() {
        return this.count;
    }

    @Override
    public boolean isEmpty() {
        return this.count == 0;
    }

    @Override
    public @Nullable V get(long key) {
        Long2ObjectOpenHashMap<V> shard = this.shards[shardIndex(key)];
        if (shard == null) {
            return this.defRetValue;
        }

        V value = shard.get(key);
        return value != null || this.defRetValue == null || shard.containsKey(key) ? value : this.defRetValue;
    }

    @Override
    public boolean containsKey(long key) {
        Long2ObjectOpenHashMap<V> shard = this.shards[shardIndex(key)];
        return shard != null && shard.containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
        for (Long2ObjectOpenHashMap<V> shard : this.shards) {
            if (shard != null && shard.containsValue(value)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public @Nullable V put(long key, V value) {
        Long2ObjectOpenHashMap<V> shard = this.writable(shardIndex(key));
        int before = shard.size();
        V previous = shard.put(key, value);
        if (shard.size() == before) {
            return previous;
        }

        this.count++;
        return this.defRetValue;
    }

    @Override
    public @Nullable V remove(long key) {
        int index = shardIndex(key);
        Long2ObjectOpenHashMap<V> shard = this.shards[index];
        // A miss must not copy a shared shard.
        if (shard == null || !shard.containsKey(key)) {
            return this.defRetValue;
        }

        this.count--;
        return this.writable(index).remove(key);
    }

    @Override
    public void putAll(Map<? extends Long, ? extends V> from) {
        for (Map.Entry<? extends Long, ? extends V> entry : from.entrySet()) {
            this.put(entry.getKey().longValue(), entry.getValue());
        }
    }

    @Override
    public @Nullable V getOrDefault(long key, @Nullable V defaultValue) {
        return this.defaults.getOrDefault(key, defaultValue);
    }

    @Override
    public @Nullable V putIfAbsent(long key, V value) {
        return this.defaults.putIfAbsent(key, value);
    }

    @Override
    public boolean remove(long key, @Nullable Object value) {
        return this.defaults.remove(key, value);
    }

    @Override
    public boolean replace(long key, @Nullable V oldValue, V newValue) {
        return this.defaults.replace(key, oldValue, newValue);
    }

    @Override
    public @Nullable V replace(long key, V value) {
        return this.defaults.replace(key, value);
    }

    @Override
    public V computeIfAbsent(long key, LongFunction<? extends V> mappingFunction) {
        return this.defaults.computeIfAbsent(key, mappingFunction);
    }

    @Override
    public V computeIfAbsent(long key, Long2ObjectFunction<? extends V> mappingFunction) {
        return this.defaults.computeIfAbsent(key, mappingFunction);
    }

    @Override
    public @Nullable V computeIfPresent(long key,
                                        BiFunction<? super Long, ? super V, ? extends @Nullable V> remappingFunction) {
        return this.defaults.computeIfPresent(key, remappingFunction);
    }

    @Override
    public @Nullable V compute(long key,
                               BiFunction<? super Long, ? super @Nullable V, ? extends @Nullable V> remappingFunction) {
        return this.defaults.compute(key, remappingFunction);
    }

    @Override
    public @Nullable V merge(long key, V value,
                             BiFunction<? super V, ? super V, ? extends @Nullable V> remappingFunction) {
        return this.defaults.merge(key, value, remappingFunction);
    }

    /** Drops every shard rather than clearing it: shared shards stay intact for the other maps. */
    @Override
    public void clear() {
        Arrays.fill(this.shards, null);
        Arrays.fill(this.owned, false);
        this.count = 0;
    }

    @Override
    public void forEach(LongObjectBiConsumer<? super V> consumer) {
        for (Long2ObjectOpenHashMap<V> shard : this.shards) {
            if (shard != null) {
                shard.forEach(consumer);
            }
        }
    }

    /** Fastutil's hash is the sum of its entries' hashes, so the shards' hashes add up to it. */
    @Override
    public int hashCode() {
        int hash = 0;
        for (Long2ObjectOpenHashMap<V> shard : this.shards) {
            if (shard != null) {
                hash += shard.hashCode();
            }
        }
        return hash;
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

    /** Shares every shard with the copy; both sides copy a shard before writing it again. */
    @Override
    public CopyOnWriteLongObjectOpenHashMap<V> clone() {
        Arrays.fill(this.owned, false);
        CopyOnWriteLongObjectOpenHashMap<V> copy =
                new CopyOnWriteLongObjectOpenHashMap<>(this.shards.clone(), this.count);
        copy.defaultReturnValue(this.defRetValue);
        return copy;
    }

    private Long2ObjectOpenHashMap<V> writable(int index) {
        Long2ObjectOpenHashMap<V> shard = this.shards[index];
        if (shard != null && this.owned[index]) {
            return shard;
        }

        Long2ObjectOpenHashMap<V> copy = shard == null ? new Long2ObjectOpenHashMap<>() : shard.clone();
        this.shards[index] = copy;
        this.owned[index] = true;
        return copy;
    }

    @Override
    public Long2ObjectMap.FastEntrySet<V> long2ObjectEntrySet() {
        return this.entries;
    }

    @Override
    public LongSet keySet() {
        return this.keys;
    }

    @Override
    public ObjectCollection<V> values() {
        return this.values;
    }
}
