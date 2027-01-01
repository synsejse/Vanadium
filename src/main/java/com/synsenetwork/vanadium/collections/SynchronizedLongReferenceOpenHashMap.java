package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import org.jspecify.annotations.Nullable;

/**
 * A {@link Long2ReferenceOpenHashMap} whose single-key operations hold its monitor, for rarely written maps that other
 * mods type concretely. Iteration and bulk views are not synchronized; callers iterate under the map's monitor
 * themselves.
 */
public final class SynchronizedLongReferenceOpenHashMap<V> extends Long2ReferenceOpenHashMap<V> {
    @Override
    public synchronized @Nullable V get(long key) {
        return super.get(key);
    }

    @Override
    public synchronized boolean containsKey(long key) {
        return super.containsKey(key);
    }

    @Override
    public synchronized @Nullable V put(long key, V value) {
        return super.put(key, value);
    }

    @Override
    public synchronized @Nullable V putIfAbsent(long key, V value) {
        return super.putIfAbsent(key, value);
    }

    @Override
    public synchronized @Nullable V remove(long key) {
        return super.remove(key);
    }

    @Override
    public synchronized boolean remove(long key, Object value) {
        return super.remove(key, value);
    }

    @Override
    public synchronized void clear() {
        super.clear();
    }
}
