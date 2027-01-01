package com.synsenetwork.vanadium.collections

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Collections installed in place of other mods' concretely typed maps. */
class CompatMapsTest {
    @Test
    fun synchronizedReferenceMapBasics() {
        val map = SynchronizedLongReferenceOpenHashMap<String>()
        assertNull(map.put(3L, "a"))
        assertEquals("a", map.get(3L))
        assertEquals("a", map.putIfAbsent(3L, "b"))
        assertTrue(map.remove(3L, "a" as Any?))
        assertFalse(map.containsKey(3L))
    }
}
