package com.synsenetwork.vanadium.collections;

import com.google.common.collect.Iterators;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import org.jctools.maps.NonBlockingHashMapLong;

import java.util.Map;
import java.util.function.Function;

/**
 * The JCTools map behind each of this package's adapters, and its contents as fastutil's collections.
 *
 * <p>Packed positions go through {@link HashCommon#mix} on their way in, and {@link HashCommon#invMix} on their way
 * out: JCTools' own hash leaves the sections of an area in clusters, where a lookup took 13 to 17 ns instead of 4
 * (26,000 sections, one thread, Ryzen 5 9600X, December 2026).
 */
final class BackingMap<V> extends NonBlockingHashMapLong<V> {
    private static final int LEAST_SLOTS = 16;
    private static final int MOST_SLOTS = 1 << 24;

    /**
     * JCTools 4.0.7 rounds the slots up to a power of two and resizes once a put probes 10 slots while the table is at
     * least half full ({@code opt_for_space} only makes it double instead of quadruple). Three slots per entry keep the
     * load at or below ~33 % and avoid multi-thread {@code help_copy} resize storms when many workers fill a fresh map
     * at once.
     */
    BackingMap(int expectedEntries) {
        super(expectedEntries <= 4 ? LEAST_SLOTS : (int) Math.min(expectedEntries * 3L, MOST_SLOTS), true);
    }

    /** The entries, each as {@code adapter} makes it from JCTools' own. Removals reach the map. */
    <E> ObjectSet<E> entriesAs(Function<Map.Entry<Long, V>, E> adapter) {
        return new AbstractObjectSet<>() {
            @Override
            public ObjectIterator<E> iterator() {
                return ObjectIterators.asObjectIterator(
                        Iterators.transform(BackingMap.this.entrySet().iterator(), adapter::apply));
            }

            @Override
            public int size() {
                return BackingMap.this.size();
            }
        };
    }

    /** The values, which take no entries to go through. Removals reach the map. */
    ObjectCollection<V> objectValues() {
        return new AbstractObjectCollection<>() {
            @Override
            public ObjectIterator<V> iterator() {
                return ObjectIterators.asObjectIterator(BackingMap.this.values().iterator());
            }

            @Override
            public int size() {
                return BackingMap.this.size();
            }
        };
    }
}
