package com.synsenetwork.vanadium

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ZgcCheckTest {
    @Test
    fun detectsZgcAndWarnsOnOtherCollectors() {
        assertTrue(ZgcCheck.isUsingZgc(listOf("ZGC Minor Pauses", "ZGC Major Pauses", "ZGC Minor Cycles", "ZGC Major Cycles")))
        assertFalse(ZgcCheck.isUsingZgc(listOf("G1 Young Generation", "G1 Old Generation")))
        assertFalse(ZgcCheck.isUsingZgc(listOf("PS Scavenge", "PS MarkSweep")))
        assertFalse(ZgcCheck.isUsingZgc(emptyList()))

        val zgcWarnings = ArrayList<String>()
        ZgcCheck.warnIfNotZgc(listOf("ZGC Minor Pauses", "ZGC Major Pauses"), zgcWarnings::add)
        assertTrue(zgcWarnings.isEmpty(), "ZGC must not emit a warning")

        val g1Warnings = ArrayList<String>()
        ZgcCheck.warnIfNotZgc(listOf("G1 Young Generation", "G1 Old Generation"), g1Warnings::add)
        assertTrue(g1Warnings.size == 1, "non-ZGC must emit the startup warning banner")
        assertTrue("-XX:+UseZGC" in g1Warnings[0] && "G1 Young Generation" in g1Warnings[0])
    }

    @Test
    fun unitTestJvmRunsWithZgc() {
        assertTrue(ZgcCheck.isUsingZgc(ZgcCheck.collectors()), "test JVM should launch with -XX:+UseZGC")
    }
}
