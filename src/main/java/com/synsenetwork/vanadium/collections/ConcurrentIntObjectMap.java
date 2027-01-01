package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.ints.AbstractInt2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jspecify.annotations.Nullable;

/**
 * Thread-safe, unboxed {@link Int2ObjectMap}, replacing vanilla's entity-ID and chunk-section-Y maps. Such keys hash
 * well as they are. What fastutil implements itself, such as {@code computeIfAbsent}, is not atomic.
 */
public final class ConcurrentIntObjectMap<V> extends AbstractInt2ObjectMap<V> {
    private static final int EXPECTED_ENTRIES = 16;

    private final BackingMap<V> backing = new BackingMap<>(EXPECTED_ENTRIES);
    private final ObjectCollection<V> values = this.backing.objectValues();

    private final ObjectSet<Int2ObjectMap.Entry<V>> entries =
            this.backing.entriesAs(entry -> new BasicEntry<>(entry.getKey().intValue(), entry.getValue()));

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public @Nullable V get(int key) {
        return this.backing.get(key);
    }

    @Override
    public boolean containsKey(int key) {
        return this.backing.containsKey(key);
    }

    @Override
    public @Nullable V put(int key, V value) {
        return this.backing.put(key, value);
    }

    @Override
    public @Nullable V remove(int key) {
        return this.backing.remove(key);
    }

    @Override
    public ObjectCollection<V> values() {
        return this.values;
    }

    @Override
    public ObjectSet<Int2ObjectMap.Entry<V>> int2ObjectEntrySet() {
        return this.entries;
    }
}
