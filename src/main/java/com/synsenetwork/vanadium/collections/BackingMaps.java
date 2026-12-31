package com.synsenetwork.vanadium.collections;

import org.jctools.maps.NonBlockingHashMapLong;

/** Creates the JCTools maps behind this package's adapters. */
final class BackingMaps {
    private static final int LEAST_SLOTS = 16;
    private static final int MOST_SLOTS = 1 << 24;

    private BackingMaps() {
    }

    /**
     * JCTools 4.0.7 rounds the slots up to a power of two and resizes once a put probes 10 slots while the table is at
     * least half full ({@code opt_for_space} only makes it double instead of quadruple). Three slots per entry keep the
     * load at or below ~33 % and avoid multi-thread {@code help_copy} resize storms when many workers fill a fresh map
     * at once.
     */
    static <V> NonBlockingHashMapLong<V> forEntries(int expectedEntries) {
        int slots = expectedEntries <= 4 ? LEAST_SLOTS : (int) Math.min(expectedEntries * 3L, MOST_SLOTS);
        return new NonBlockingHashMapLong<>(slots, true);
    }
}
