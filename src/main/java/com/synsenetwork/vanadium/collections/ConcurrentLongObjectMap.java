package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jspecify.annotations.Nullable;

import java.util.function.BiFunction;

/**
 * Thread-safe, unboxed {@link Long2ObjectMap} for packed positions, replacing vanilla's maps that workers read and
 * write. {@link #putIfAbsent} and {@link #compute} are atomic; what fastutil implements itself is not.
 */
public final class ConcurrentLongObjectMap<V> extends AbstractLong2ObjectMap<V> {
    private static final int EXPECTED_ENTRIES = 16;

    private final BackingMap<V> backing;
    private final ObjectCollection<V> values;
    private final ObjectSet<Long2ObjectMap.Entry<V>> entries;

    public ConcurrentLongObjectMap() {
        this(EXPECTED_ENTRIES);
    }

    public ConcurrentLongObjectMap(int expectedEntries) {
        this.backing = new BackingMap<>(expectedEntries);
        this.values = this.backing.objectValues();
        this.entries = this.backing.entriesAs(
                entry -> new BasicEntry<>(HashCommon.invMix(entry.getKey()), entry.getValue()));
    }

    @Override
    public int size() {
        return this.backing.size();
    }

    @Override
    public @Nullable V get(long key) {
        return this.backing.get(HashCommon.mix(key));
    }

    @Override
    public boolean containsKey(long key) {
        return this.backing.containsKey(HashCommon.mix(key));
    }

    @Override
    public @Nullable V put(long key, V value) {
        return this.backing.put(HashCommon.mix(key), value);
    }

    @Override
    public @Nullable V putIfAbsent(long key, V value) {
        return this.backing.putIfAbsent(HashCommon.mix(key), value);
    }

    @Override
    public @Nullable V remove(long key) {
        return this.backing.remove(HashCommon.mix(key));
    }

    /** Runs {@code function} again if another thread changed the entry meanwhile. */
    @Override
    public @Nullable V compute(long key,
                               BiFunction<? super Long, ? super @Nullable V, ? extends @Nullable V> function) {
        return this.backing.compute(HashCommon.mix(key), (_, value) -> function.apply(key, value));
    }

    @Override
    public void clear() {
        this.backing.clear();
    }

    @Override
    public ObjectCollection<V> values() {
        return this.values;
    }

    @Override
    public ObjectSet<Long2ObjectMap.Entry<V>> long2ObjectEntrySet() {
        return this.entries;
    }
}
