package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jctools.maps.NonBlockingHashMapLong;
import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.LongFunction;

/**
 * Thread-safe, unboxed {@link Long2ObjectMap} over JCTools' {@link NonBlockingHashMapLong}, replacing vanilla's
 * long-keyed maps that workers read and write. Keys are stored through {@link PackedPositionKeys} so packed chunk and
 * section keys do not cluster on the low bits of {@code NonBlockingHashMapLong}'s hash; views expose the original keys.
 * Point reads and writes are lock-free and never box keys; the compute and merge family serializes per stripe on misses
 * and updates so mapping functions run atomically.
 */
public final class ConcurrentLongObjectMap<V> extends AbstractLong2ObjectMap<V> {
    private static final int EXPECTED_ENTRIES = 16;
    private static final int COMPUTE_STRIPES = 32;

    /** Removals reach the backing map. */
    private record EntryIterator<V>(Iterator<Map.Entry<Long, V>> source)

            implements ObjectIterator<Long2ObjectMap.Entry<V>> {
        @Override
        public boolean hasNext() {
            return this.source.hasNext();
        }

        @Override
        public Long2ObjectMap.Entry<V> next() {
            return new Entry<>(this.source.next());
        }

        @Override
        public void remove() {
            this.source.remove();
        }
    }

    /** Writes through to the backing entry. */
    private static final class Entry<V> extends AbstractLong2ObjectMap.BasicEntry<V> {
        private final Map.Entry<Long, V> source;

        private Entry(Map.Entry<Long, V> source) {
            super(PackedPositionKeys.unmix(source.getKey()), source.getValue());
            this.source = source;
        }

        @Override
        public V setValue(V value) {
            this.value = value;
            return this.source.setValue(value);
        }
    }

    private final NonBlockingHashMapLong<V> backing;

    /** Created by the first computation; most maps never need them. */
    private volatile Object @Nullable [] computeStripes;

    private final ObjectSet<Long2ObjectMap.Entry<V>> entries = new AbstractObjectSet<>() {
        @Override
        public ObjectIterator<Long2ObjectMap.Entry<V>> iterator() {
            return new EntryIterator<>(ConcurrentLongObjectMap.this.backing.entrySet().iterator());
        }

        @Override
        public int size() {
            return ConcurrentLongObjectMap.this.backing.size();
        }
    };

    public ConcurrentLongObjectMap() {
        this(EXPECTED_ENTRIES);
    }

    public ConcurrentLongObjectMap(int expectedEntries) {
        this.backing = BackingMaps.forEntries(expectedEntries);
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
    public @Nullable V get(long key) {
        return this.orDefault(this.backing.get(PackedPositionKeys.mix(key)));
    }

    @Override
    public @Nullable V getOrDefault(long key, @Nullable V defaultValue) {
        V value = this.backing.get(PackedPositionKeys.mix(key));
        return value != null ? value : defaultValue;
    }

    @Override
    public boolean containsKey(long key) {
        return this.backing.containsKey(PackedPositionKeys.mix(key));
    }

    @Override
    public boolean containsValue(@Nullable Object value) {
        return value != null && this.backing.containsValue(value);
    }

    @Override
    public @Nullable V put(long key, V value) {
        return this.orDefault(this.backing.put(PackedPositionKeys.mix(key), value));
    }

    @Override
    public @Nullable V remove(long key) {
        return this.orDefault(this.backing.remove(PackedPositionKeys.mix(key)));
    }

    @Override
    public boolean remove(long key, @Nullable Object value) {
        if (value == null) {
            return false;
        }

        long mixed = PackedPositionKeys.mix(key);
        while (true) {
            V current = this.backing.get(mixed);
            if (current == null || !current.equals(value)) {
                return false;
            }
            // JCTools compares putIfMatch's return value by identity; pass the reference just read.
            if (this.backing.remove(mixed, current)) {
                return true;
            }
        }
    }

    @Override
    public @Nullable V putIfAbsent(long key, V value) {
        return this.orDefault(this.backing.putIfAbsent(PackedPositionKeys.mix(key), value));
    }

    @Override
    public @Nullable V replace(long key, V value) {
        return this.orDefault(this.backing.replace(PackedPositionKeys.mix(key), value));
    }

    @Override
    public boolean replace(long key, @Nullable V oldValue, V newValue) {
        if (oldValue == null) {
            return false;
        }

        long mixed = PackedPositionKeys.mix(key);
        while (true) {
            V current = this.backing.get(mixed);
            if (current == null || !current.equals(oldValue)) {
                return false;
            }
            if (this.backing.replace(mixed, current, newValue)) {
                return true;
            }
        }
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    @Override
    public @Nullable V computeIfAbsent(long key, LongFunction<? extends V> mappingFunction) {
        long mixed = PackedPositionKeys.mix(key);
        V existing = this.backing.get(mixed);
        if (existing != null) {
            return existing;
        }

        synchronized (this.computeStripe(mixed)) {
            V rechecked = this.backing.get(mixed);
            if (rechecked != null) {
                return rechecked;
            }

            V computed = mappingFunction.apply(key);
            return computed != null ? this.publish(mixed, computed) : this.defRetValue;
        }
    }

    /** A partial function that does not define {@code key} leaves the map unchanged. */
    @Override
    public @Nullable V computeIfAbsent(long key, Long2ObjectFunction<? extends V> mappingFunction) {
        long mixed = PackedPositionKeys.mix(key);
        V existing = this.backing.get(mixed);
        if (existing != null) {
            return existing;
        }
        if (!mappingFunction.containsKey(key)) {
            return this.defRetValue;
        }

        synchronized (this.computeStripe(mixed)) {
            V rechecked = this.backing.get(mixed);
            if (rechecked != null) {
                return rechecked;
            }
            if (!mappingFunction.containsKey(key)) {
                return this.defRetValue;
            }

            V computed = mappingFunction.get(key);
            return computed != null ? this.publish(mixed, computed) : this.defRetValue;
        }
    }

    @Override
    public @Nullable V computeIfPresent(long key,
                                        BiFunction<? super Long, ? super V, ? extends @Nullable V> remappingFunction) {
        long mixed = PackedPositionKeys.mix(key);
        if (this.backing.get(mixed) == null) {
            return this.defRetValue;
        }

        synchronized (this.computeStripe(mixed)) {
            while (true) {
                V old = this.backing.get(mixed);
                if (old == null) {
                    return this.defRetValue;
                }

                V next = remappingFunction.apply(key, old);
                if (next == null) {
                    if (this.backing.remove(mixed, old)) {
                        return this.defRetValue;
                    }
                } else if (this.backing.replace(mixed, old, next)) {
                    return next;
                }
            }
        }
    }

    @Override
    public @Nullable V compute(long key,
                               BiFunction<? super Long, ? super @Nullable V, ? extends @Nullable V> remappingFunction) {
        long mixed = PackedPositionKeys.mix(key);
        synchronized (this.computeStripe(mixed)) {
            while (true) {
                V old = this.backing.get(mixed);
                V next = remappingFunction.apply(key, old);
                if (next == null) {
                    if (old == null || this.backing.remove(mixed, old)) {
                        return this.defRetValue;
                    }
                } else if (old == null) {
                    if (this.backing.putIfAbsent(mixed, next) == null) {
                        return next;
                    }
                } else if (this.backing.replace(mixed, old, next)) {
                    return next;
                }
            }
        }
    }

    @Override
    public @Nullable V merge(long key, V value,
                             BiFunction<? super V, ? super V, ? extends @Nullable V> remappingFunction) {
        if (value == null) {
            throw new IllegalStateException("null value");
        }

        long mixed = PackedPositionKeys.mix(key);
        synchronized (this.computeStripe(mixed)) {
            while (true) {
                V old = this.backing.get(mixed);
                if (old == null) {
                    if (this.backing.putIfAbsent(mixed, value) == null) {
                        return value;
                    }

                    continue;
                }

                V next = remappingFunction.apply(old, value);
                if (next == null) {
                    if (this.backing.remove(mixed, old)) {
                        return this.defRetValue;
                    }
                } else if (this.backing.replace(mixed, old, next)) {
                    return next;
                }
            }
        }
    }

    private @Nullable V orDefault(@Nullable V value) {
        return value != null ? value : this.defRetValue;
    }

    /** Stores what was computed, unless a plain write came first. */
    private V publish(long mixed, V computed) {
        V raced = this.backing.putIfAbsent(mixed, computed);
        return raced != null ? raced : computed;
    }

    private Object computeStripe(long mixed) {
        Object[] stripes = this.computeStripes;
        if (stripes == null) {
            stripes = this.createComputeStripes();
        }
        return stripes[(int) mixed & (COMPUTE_STRIPES - 1)];
    }

    private synchronized Object[] createComputeStripes() {
        Object[] existing = this.computeStripes;
        if (existing != null) {
            return existing;
        }

        Object[] created = new Object[COMPUTE_STRIPES];
        for (int i = 0; i < created.length; i++) {
            created[i] = new Object();
        }
        this.computeStripes = created;
        return created;
    }

    @Override
    public ObjectSet<Long2ObjectMap.Entry<V>> long2ObjectEntrySet() {
        return this.entries;
    }
}
