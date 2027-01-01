package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class CrowdBenchSettingsTest {
    private static FixtureSettings settings(Map<String, String> properties) {
        return CrowdBenchSettings.of(new StrictProperties(properties::get));
    }

    @Test
    void defaultsDescribeACrowdOfRealConnections() {
        FixtureSettings settings = settings(Map.of());
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), settings.jvmArgs());
        assertEquals(8L + (600 + 2 * 400) / 300, settings.timeoutMinutes());
        assertEquals(3L, settings.outputs().get("crowd-bench/windows.csv"));

        ServerSettings server = settings.serverSettings();
        assertEquals("false", server.serverProperties().get("online-mode"));
        // Those who join during the stutters find room.
        assertEquals("80", server.serverProperties().get("max-players"));
        assertEquals(Map.of("enabled", "true", "workers", "0"), server.vanadium());
        assertNull(server.c2meParallelism());
    }

    @Test
    void optionsOfOneArmReachTheConfiguration() {
        assertEquals(Map.of("enabled", "true", "workers", "0", "carryOver", "false", "idleWorkers", "\"hot\""),
                settings(Map.of("crowd.options", "carryOver=false, idleWorkers=\"hot\"")).serverSettings().vanadium());
    }

    /** The arms alternate in blocks of four windows, so that a drift during the run hits both alike. */
    @Test
    void comparedOptionsNeedWholeBlocksOfWindows() {
        settings(Map.of("crowd.compare", "fastPaths=false", "crowd.windows", "4"));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of("crowd.compare", "fastPaths=false", "crowd.windows", "6")));
    }
}
