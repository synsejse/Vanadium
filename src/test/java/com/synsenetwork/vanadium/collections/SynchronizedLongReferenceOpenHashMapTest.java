package com.synsenetwork.vanadium.collections;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Collections installed in place of other mods' concretely typed maps. */
final class SynchronizedLongReferenceOpenHashMapTest {
    @Test
    void synchronizedReferenceMapBasics() {
        SynchronizedLongReferenceOpenHashMap<String> map = new SynchronizedLongReferenceOpenHashMap<>();
        assertNull(map.put(3L, "a"));
        assertEquals("a", map.get(3L));
        assertEquals("a", map.putIfAbsent(3L, "b"));
        assertTrue(map.remove(3L, "a"));
        assertFalse(map.containsKey(3L));
    }
}
