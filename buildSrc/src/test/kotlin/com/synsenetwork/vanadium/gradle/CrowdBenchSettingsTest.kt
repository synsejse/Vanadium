package com.synsenetwork.vanadium.gradle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CrowdBenchSettingsTest {
    private fun settings(vararg properties: Pair<String, String>) = CrowdBenchSettings(mapOf(*properties)::get)

    @Test
    fun defaultsDescribeACrowdOfRealConnections() {
        val settings = settings()
        assertEquals(listOf("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), settings.jvmArgs)
        assertEquals("60", settings.systemProperties["vanadium.crowd.players"])
        assertEquals("", settings.systemProperties["vanadium.crowd.stutters"])
        assertEquals("", settings.systemProperties["vanadium.crowd.compare"])
        val live = settings.liveSettings
        assertEquals("false", live.serverProperties["online-mode"])
        assertEquals(mapOf("enabled" to "true", "workers" to "0"), live.vanadium)
        assertEquals(null, live.c2meParallelism)
        assertEquals(8L + (600 + 2 * 400) / 300, settings.timeoutMinutes)
        assertEquals(3L, settings.expectedOutputs()["crowd-bench/windows.csv"])
        assertTrue("vanadium/results/crowd-bench-*.json" in settings.expectedOutputs())
    }

    @Test
    fun thoseWhoJoinDuringTheStuttersFindRoom() {
        val settings = settings("crowd.players" to "100", "crowd.stutters" to "join_20,tnt_40")
        assertEquals("120", settings.liveSettings.serverProperties["max-players"])
        assertEquals("join_20,tnt_40", settings.systemProperties["vanadium.crowd.stutters"])
    }

    @Test
    fun optionsOfOneArmReachTheConfigurationAndThoseComparedReachTheBench() {
        val settings = settings("crowd.options" to "carryOver=false, idleWorkers=\"hot\"", "crowd.compare" to "fastPaths=false", "crowd.windows" to "4")
        assertEquals(mapOf("enabled" to "true", "workers" to "0", "carryOver" to "false", "idleWorkers" to "\"hot\""), settings.liveSettings.vanadium)
        assertEquals("fastPaths=false", settings.systemProperties["vanadium.crowd.compare"])
        // The arms alternate in blocks of four windows, so that a drift during the run hits both alike.
        assertFailsWith<IllegalArgumentException> { settings("crowd.compare" to "fastPaths=false", "crowd.windows" to "6") }
        assertFailsWith<IllegalArgumentException> { settings("crowd.options" to "carryOver") }
    }

    @Test
    fun rejectsInvalidValuesBeforeLaunch() {
        assertFailsWith<IllegalArgumentException> { settings("crowd.players" to "0") }
        assertFailsWith<IllegalArgumentException> { settings("crowd.mobs" to "many") }
        assertFailsWith<IllegalArgumentException> { settings("crowd.heap" to "3") }
        assertFailsWith<IllegalArgumentException> { settings("crowd.enabled" to "yes") }
    }
}
