package com.synsenetwork.vanadium.generation;

import it.unimi.dsi.fastutil.HashCommon;
import org.jspecify.annotations.Nullable;

import java.util.AbstractMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;

/**
 * How generator threads share values that follow from their key alone. {@code ConcurrentHashMap} makes a value while it
 * holds a part of the map, and takes the same monitor for many lookups of what is there already. Here nobody ever
 * waits. Threads that miss the same value each make their own, and all go on with the first one published.
 *
 * <p>A bucket is an immutable chain that an insertion replaces as a whole, as in {@code SlotTable}. The array never
 * grows and nothing is ever removed. So this is for the few hundred keys that a world's settings and data packs define,
 * and not for positions: beyond a key per bucket, lookups get slower by degrees.
 *
 * <p>A {@link Map} because it stands in for vanilla's. It has what is called there, {@link #get} and
 * {@link #computeIfAbsent}. Anything that asks for the entries or changes them in another way fails. Any thread.
 */
public final class FirstPublished<K, V> extends AbstractMap<K, V> {
    /** A power of two. Vanilla has 64 noises and about as many density functions. */
    private static final int BUCKETS = 256;

    /** @param hash the key's own. Comparing it first spares most comparisons of density functions, which are trees. */
    private record Node<K, V>(int hash, K key, V value, @Nullable Node<K, V> next) {
    }

    private final AtomicReferenceArray<@Nullable Node<K, V>> buckets = new AtomicReferenceArray<>(BUCKETS);

    @Override
    public @Nullable V get(Object key) {
        int hash = key.hashCode();
        return find(this.buckets.get(indexOf(hash)), hash, key);
    }

    /**
     * The same value each time for equal keys.
     *
     * @param create makes an equivalent immutable value each time it gets the same key, and never null. It runs without
     * a lock, more than once if several threads miss the key together, and may ask this map for other keys.
     */
    @Override
    public V computeIfAbsent(K key, Function<? super K, ? extends V> create) {
        int hash = key.hashCode();
        int index = indexOf(hash);
        V known = find(this.buckets.get(index), hash, key);
        if (known != null) {
            return known;
        }

        V created = Objects.requireNonNull(create.apply(key), "no value was made for the key");
        while (true) {
            Node<K, V> head = this.buckets.get(index);
            V first = find(head, hash, key);
            if (first != null) {
                return first;
            }

            // Only fails if another thread has added a key to this bucket.
            if (this.buckets.compareAndSet(index, head, new Node<>(hash, key, created, head))) {
                return created;
            }
        }
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        throw new UnsupportedOperationException("only single keys can be looked up");
    }

    private static <K, V> @Nullable V find(@Nullable Node<K, V> head, int hash, Object key) {
        for (Node<K, V> node = head; node != null; node = node.next) {
            if (node.hash == hash && (node.key == key || node.key.equals(key))) {
                return node.value;
            }
        }
        return null;
    }

    private static int indexOf(int hash) {
        return HashCommon.mix(hash) & BUCKETS - 1;
    }
}
