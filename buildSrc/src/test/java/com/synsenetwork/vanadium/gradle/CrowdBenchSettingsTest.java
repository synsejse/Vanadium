package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CrowdBenchSettingsTest {
    private static CrowdBenchSettings settings(Map<String, String> properties) {
        return new CrowdBenchSettings(properties::get);
    }

    @Test
    void defaultsDescribeACrowdOfRealConnections() {
        CrowdBenchSettings settings = settings(Map.of());
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), settings.jvmArgs());
        assertEquals("60", settings.systemProperties().get("vanadium.crowd.players"));
        assertEquals("", settings.systemProperties().get("vanadium.crowd.stutters"));
        assertEquals("", settings.systemProperties().get("vanadium.crowd.compare"));

        LiveSettings live = settings.liveSettings();
        assertEquals("false", live.serverProperties().get("online-mode"));
        assertEquals(Map.of("enabled", "true", "workers", "0"), live.vanadium());
        assertNull(live.c2meParallelism());
        assertEquals(8L + (600 + 2 * 400) / 300, settings.timeoutMinutes());
        assertEquals(3L, settings.expectedOutputs().get("crowd-bench/windows.csv"));
        assertTrue(settings.expectedOutputs().containsKey("vanadium/results/crowd-bench-*.json"));
    }

    @Test
    void thoseWhoJoinDuringTheStuttersFindRoom() {
        CrowdBenchSettings settings = settings(Map.of("crowd.players", "100", "crowd.stutters", "join_20,tnt_40"));
        assertEquals("120", settings.liveSettings().serverProperties().get("max-players"));
        assertEquals("join_20,tnt_40", settings.systemProperties().get("vanadium.crowd.stutters"));
    }

    @Test
    void optionsOfOneArmReachTheConfigurationAndThoseComparedReachTheBench() {
        CrowdBenchSettings settings = settings(Map.of("crowd.options", "carryOver=false, idleWorkers=\"hot\"",
                "crowd.compare", "fastPaths=false", "crowd.windows", "4"));
        assertEquals(Map.of("enabled", "true", "workers", "0", "carryOver", "false", "idleWorkers", "\"hot\""),
                settings.liveSettings().vanadium());
        assertEquals("fastPaths=false", settings.systemProperties().get("vanadium.crowd.compare"));
        // The arms alternate in blocks of four windows, so that a drift during the run hits both alike.
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of("crowd.compare", "fastPaths=false", "crowd.windows", "6")));
        assertRejected("crowd.options", "carryOver");
    }

    @Test
    void rejectsInvalidValuesBeforeLaunch() {
        assertRejected("crowd.players", "0");
        assertRejected("crowd.mobs", "many");
        assertRejected("crowd.heap", "3");
        assertRejected("crowd.enabled", "yes");
    }

    private static void assertRejected(String name, String value) {
        assertThrows(IllegalArgumentException.class, () -> settings(Map.of(name, value)), name + "=" + value);
    }
}
