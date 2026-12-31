package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class MixedBenchSettingsTest {
    private static FixtureSettings settings(Map<String, String> properties) {
        return MixedBenchSettings.of(new StrictProperties(properties::get));
    }

    @Test
    void defaultsDescribeAnEnabledRunOnGeneratedTerrain() {
        FixtureSettings settings = settings(Map.of());
        assertEquals(List.of("-Xms4g", "-Xmx4g", "-XX:+UseZGC"), settings.jvmArgs());
        assertEquals(15L + 7600 / 600, settings.timeoutMinutes());

        ServerSettings server = settings.serverSettings();
        assertEquals("minecraft:normal", server.serverProperties().get("level-type"));
        assertEquals("8", server.serverProperties().get("max-players"));
        // Without parallelSpawning, as in the runs that earlier results are from.
        assertEquals(Map.of("enabled", "true", "workers", "0", "isolation", "2"), server.vanadium());
        assertNull(server.c2meParallelism());
    }

    @Test
    void serialModeDisablesVanadiumAndKeepsEveryOtherSetting() {
        Map<String, String> properties = new HashMap<>(Map.of("mixed.workers", "24", "mixed.c2me", "8"));
        ServerSettings enabled = settings(properties).serverSettings();
        properties.put("mixed.mode", "serial");

        Map<String, String> vanadium = new HashMap<>(enabled.vanadium());
        vanadium.put("enabled", "false");
        assertEquals(new ServerSettings(enabled.serverProperties(), vanadium, 8),
                settings(properties).serverSettings());
    }

    @Test
    void serialSpawningNeedsAnEnabledRun() {
        assertEquals("false", settings(Map.of("mixed.parallelSpawning", "false"))
                .serverSettings().vanadium().get("parallelSpawning"));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of("mixed.mode", "serial", "mixed.parallelSpawning", "false")));
    }

    @Test
    void expectedOutputsCoverEveryTickWindowAndRequestedLog() {
        Map<String, Long> outputs =
                settings(Map.of("mixed.warmup", "0", "mixed.window", "20", "mixed.windows", "3")).outputs();
        assertEquals(4L, outputs.get("mixed-bench/windows.csv"));
        assertEquals(61L, outputs.get("mixed-bench/ticks.csv"));
        assertEquals(7L, outputs.get("mixed-bench/boundaries.csv"));
        assertFalse(outputs.containsKey("gc.log"));

        FixtureSettings logged = settings(Map.of("mixed.gcLog", "true", "mixed.jvmArgs", "-XX:+AlwaysPreTouch"));
        assertEquals(1L, logged.outputs().get("gc.log"));
        assertEquals(List.of("-Xms4g", "-Xmx4g", "-XX:+UseZGC", MixedBenchSettings.GC_LOG, "-XX:+AlwaysPreTouch"),
                logged.jvmArgs());
    }
}
