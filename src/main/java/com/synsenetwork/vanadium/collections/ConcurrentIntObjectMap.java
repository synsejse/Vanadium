package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.ints.AbstractInt2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectFunction;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jctools.maps.NonBlockingHashMapLong;
import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

/**
 * Thread-safe, unboxed {@link Int2ObjectMap} over JCTools' {@link NonBlockingHashMapLong}, replacing vanilla's
 * entity-ID and chunk-section-Y maps. Sequential int keys hash well directly as longs; point reads and writes are
 * lock-free and never box keys, while the compute and merge family serializes per stripe on misses and updates so
 * mapping functions run atomically.
 */
public final class ConcurrentIntObjectMap<V> extends AbstractInt2ObjectMap<V> {
    private static final int EXPECTED_ENTRIES = 16;
    private static final int COMPUTE_STRIPES = 32;

    /** Removals reach the backing map. */
    private record EntryIterator<V>(Iterator<Map.Entry<Long, V>> source)

            implements ObjectIterator<Int2ObjectMap.Entry<V>> {
        @Override
        public boolean hasNext() {
            return this.source.hasNext();
        }

        @Override
        public Int2ObjectMap.Entry<V> next() {
            return new Entry<>(this.source.next());
        }

        @Override
        public void remove() {
            this.source.remove();
        }
    }

    /** Writes through to the backing entry. */
    private static final class Entry<V> extends AbstractInt2ObjectMap.BasicEntry<V> {
        private final Map.Entry<Long, V> source;

        private Entry(Map.Entry<Long, V> source) {
            super(source.getKey().intValue(), source.getValue());
            this.source = source;
        }

        @Override
        public V setValue(V value) {
            this.value = value;
            return this.source.setValue(value);
        }
    }

    private final NonBlockingHashMapLong<V> backing = BackingMaps.forEntries(EXPECTED_ENTRIES);

    /** Created by the first computation; most maps never need them. */
    private volatile Object @Nullable [] computeStripes;

    private final ObjectSet<Int2ObjectMap.Entry<V>> entries = new AbstractObjectSet<>() {
        @Override
        public ObjectIterator<Int2ObjectMap.Entry<V>> iterator() {
            return new EntryIterator<>(ConcurrentIntObjectMap.this.backing.entrySet().iterator());
        }

        @Override
        public int size() {
            return ConcurrentIntObjectMap.this.backing.size();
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
    public @Nullable V get(int key) {
        return this.orDefault(this.backing.get(key));
    }

    @Override
    public @Nullable V getOrDefault(int key, @Nullable V defaultValue) {
        V value = this.backing.get(key);
        return value != null ? value : defaultValue;
    }

    @Override
    public boolean containsKey(int key) {
        return this.backing.containsKey(key);
    }

    @Override
    public boolean containsValue(@Nullable Object value) {
        return value != null && this.backing.containsValue(value);
    }

    @Override
    public @Nullable V put(int key, V value) {
        return this.orDefault(this.backing.put(key, value));
    }

    @Override
    public @Nullable V remove(int key) {
        return this.orDefault(this.backing.remove(key));
    }

    @Override
    public boolean remove(int key, @Nullable Object value) {
        if (value == null) {
            return false;
        }

        while (true) {
            V current = this.backing.get(key);
            if (current == null || !current.equals(value)) {
                return false;
            }
            // JCTools compares putIfMatch's return value by identity; pass the reference just read.
            if (this.backing.remove(key, current)) {
                return true;
            }
        }
    }

    @Override
    public @Nullable V putIfAbsent(int key, V value) {
        return this.orDefault(this.backing.putIfAbsent(key, value));
    }

    @Override
    public @Nullable V replace(int key, V value) {
        return this.orDefault(this.backing.replace(key, value));
    }

    @Override
    public boolean replace(int key, @Nullable V oldValue, V newValue) {
        if (oldValue == null) {
            return false;
        }

        while (true) {
            V current = this.backing.get(key);
            if (current == null || !current.equals(oldValue)) {
                return false;
            }
            if (this.backing.replace(key, current, newValue)) {
                return true;
            }
        }
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    @Override
    public @Nullable V computeIfAbsent(int key, IntFunction<? extends V> mappingFunction) {
        V existing = this.backing.get(key);
        if (existing != null) {
            return existing;
        }

        synchronized (this.computeStripe(key)) {
            V rechecked = this.backing.get(key);
            if (rechecked != null) {
                return rechecked;
            }

            V computed = mappingFunction.apply(key);
            return computed != null ? this.publish(key, computed) : this.defRetValue;
        }
    }

    /** A partial function that does not define {@code key} leaves the map unchanged. */
    @Override
    public @Nullable V computeIfAbsent(int key, Int2ObjectFunction<? extends V> mappingFunction) {
        V existing = this.backing.get(key);
        if (existing != null) {
            return existing;
        }
        if (!mappingFunction.containsKey(key)) {
            return this.defRetValue;
        }

        synchronized (this.computeStripe(key)) {
            V rechecked = this.backing.get(key);
            if (rechecked != null) {
                return rechecked;
            }
            if (!mappingFunction.containsKey(key)) {
                return this.defRetValue;
            }

            V computed = mappingFunction.get(key);
            return computed != null ? this.publish(key, computed) : this.defRetValue;
        }
    }

    @Override
    public @Nullable V computeIfPresent(int key,
                                        BiFunction<? super Integer, ? super V,
                                                ? extends @Nullable V> remappingFunction) {
        if (this.backing.get(key) == null) {
            return this.defRetValue;
        }

        synchronized (this.computeStripe(key)) {
            while (true) {
                V old = this.backing.get(key);
                if (old == null) {
                    return this.defRetValue;
                }

                V next = remappingFunction.apply(key, old);
                if (next == null) {
                    if (this.backing.remove(key, old)) {
                        return this.defRetValue;
                    }
                } else if (this.backing.replace(key, old, next)) {
                    return next;
                }
            }
        }
    }

    @Override
    public @Nullable V compute(int key,
                               BiFunction<? super Integer, ? super @Nullable V,
                                       ? extends @Nullable V> remappingFunction) {
        synchronized (this.computeStripe(key)) {
            while (true) {
                V old = this.backing.get(key);
                V next = remappingFunction.apply(key, old);
                if (next == null) {
                    if (old == null || this.backing.remove(key, old)) {
                        return this.defRetValue;
                    }
                } else if (old == null) {
                    if (this.backing.putIfAbsent(key, next) == null) {
                        return next;
                    }
                } else if (this.backing.replace(key, old, next)) {
                    return next;
                }
            }
        }
    }

    @Override
    public @Nullable V merge(int key, V value,
                             BiFunction<? super V, ? super V, ? extends @Nullable V> remappingFunction) {
        if (value == null) {
            throw new IllegalStateException("null value");
        }

        synchronized (this.computeStripe(key)) {
            while (true) {
                V old = this.backing.get(key);
                if (old == null) {
                    if (this.backing.putIfAbsent(key, value) == null) {
                        return value;
                    }

                    continue;
                }

                V next = remappingFunction.apply(old, value);
                if (next == null) {
                    if (this.backing.remove(key, old)) {
                        return this.defRetValue;
                    }
                } else if (this.backing.replace(key, old, next)) {
                    return next;
                }
            }
        }
    }

    private @Nullable V orDefault(@Nullable V value) {
        return value != null ? value : this.defRetValue;
    }

    /** Stores what was computed, unless a plain write came first. */
    private V publish(int key, V computed) {
        V raced = this.backing.putIfAbsent(key, computed);
        return raced != null ? raced : computed;
    }

    private Object computeStripe(int key) {
        Object[] stripes = this.computeStripes;
        if (stripes == null) {
            stripes = this.createComputeStripes();
        }
        return stripes[key & (COMPUTE_STRIPES - 1)];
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
    public ObjectSet<Int2ObjectMap.Entry<V>> int2ObjectEntrySet() {
        return this.entries;
    }
}
