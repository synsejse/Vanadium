package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MixedBenchSettingsTest {
    private static MixedBenchSettings settings(Map<String, String> properties) {
        return new MixedBenchSettings(properties::get);
    }

    @Test
    void defaultsDescribeAPacedEnabledRunOnGeneratedTerrain() {
        MixedBenchSettings settings = settings(Map.of());
        assertEquals("enabled", settings.systemProperties().get("vanadium.mixed.mode"));
        assertEquals("1200", settings.systemProperties().get("vanadium.mixed.window"));
        assertEquals("false", settings.systemProperties().get("vanadium.mixed.sprint"));
        assertEquals(List.of("-Xms4g", "-Xmx4g", "-XX:+UseZGC"), settings.jvmArgs());

        LiveSettings live = settings.liveSettings();
        assertEquals("minecraft:normal", live.serverProperties().get("level-type"));
        assertEquals("8", live.serverProperties().get("max-players"));
        assertEquals("true", live.vanadium().get("enabled"));
        assertNull(live.c2meParallelism());
        assertEquals(15L + 7600 / 600, settings.timeoutMinutes());
    }

    @Test
    void serialModeDisablesVanadiumAndKeepsEveryOtherSetting() {
        Map<String, String> properties = new HashMap<>(Map.of("mixed.workers", "24", "mixed.c2me", "8",
                "mixed.jvmArgs", " -XX:+AlwaysPreTouch  -XX:+UseTransparentHugePages "));
        MixedBenchSettings enabled = settings(properties);
        properties.put("mixed.mode", "serial");
        MixedBenchSettings serial = settings(properties);

        Map<String, String> expected = new HashMap<>(enabled.liveSettings().vanadium());
        expected.put("enabled", "false");
        assertEquals(expected, serial.liveSettings().vanadium());
        assertEquals(enabled.liveSettings().serverProperties(), serial.liveSettings().serverProperties());
        assertEquals(8, serial.liveSettings().c2meParallelism());
        assertEquals(List.of("-XX:+AlwaysPreTouch", "-XX:+UseTransparentHugePages"), extraArgs(serial));
    }

    /** Behind the heap's two and the collector. */
    private static List<String> extraArgs(MixedBenchSettings settings) {
        return settings.jvmArgs().subList(3, settings.jvmArgs().size());
    }

    @Test
    void serialSpawningArmWritesOnlyItsKey() {
        MixedBenchSettings standard = settings(Map.of("mixed.workers", "24"));
        assertEquals("true", standard.systemProperties().get("vanadium.mixed.parallelSpawning"));
        assertFalse(standard.liveSettings().vanadium().containsKey("parallelSpawning"),
                "default runs keep their earlier vanadium.toml");

        MixedBenchSettings serialSpawning =
                settings(Map.of("mixed.workers", "24", "mixed.parallelSpawning", "false"));
        assertEquals("false", serialSpawning.systemProperties().get("vanadium.mixed.parallelSpawning"));
        Map<String, String> expected = new HashMap<>(standard.liveSettings().vanadium());
        expected.put("parallelSpawning", "false");
        assertEquals(expected, serialSpawning.liveSettings().vanadium());
        assertEquals("true", serialSpawning.liveSettings().vanadium().get("enabled"));
        assertThrows(IllegalArgumentException.class,
                () -> settings(Map.of("mixed.mode", "serial", "mixed.parallelSpawning", "false")));
        assertRejected("mixed.parallelSpawning", "no");
    }

    @Test
    void everyRunUsesZgcAndGcLoggingIsOptIn() {
        assertEquals("200", settings(Map.of()).systemProperties().get("vanadium.mixed.jfrLead"));
        assertEquals("1", settings(Map.of("mixed.jfrLead", "1")).systemProperties().get("vanadium.mixed.jfrLead"));
        assertTrue(settings(Map.of()).jvmArgs().stream().noneMatch(arg -> arg.startsWith("-Xlog")));

        MixedBenchSettings logged =
                settings(Map.of("mixed.gcLog", "true", "mixed.jvmArgs", "-XX:+AlwaysPreTouch"));
        assertEquals(List.of("-Xms4g", "-Xmx4g", "-XX:+UseZGC", MixedBenchSettings.GC_LOG, "-XX:+AlwaysPreTouch"),
                logged.jvmArgs());
        assertEquals(1, logged.jvmArgs().stream().filter(arg -> arg.matches("-XX:\\+Use\\w+GC")).count());
        assertTrue(MixedBenchSettings.GC_LOG.contains("uptimenanos"));
        assertTrue(MixedBenchSettings.GC_LOG.contains("file=gc.log"));

        // Every run uses ZGC; a second collector flag would make the JVM refuse to start.
        for (String flag : List.of("-XX:+UseZGC", "-XX:+UseG1GC", "-XX:-UseG1GC", "-XX:+UseParallelGC",
                "-XX:+UseShenandoahGC")) {
            assertRejected("mixed.jvmArgs", "-XX:+AlwaysPreTouch " + flag);
        }
        assertEquals(List.of("-XX:+UseStringDeduplication", "-XX:ZUncommitDelay=60"),
                extraArgs(settings(Map.of("mixed.jvmArgs", "-XX:+UseStringDeduplication -XX:ZUncommitDelay=60"))));
    }

    @Test
    void requestedGcLogCannotBeRedirectedOrDisabled() {
        for (String flag : List.of("-Xloggc:gc.log", "-Xlog:gc:file=gc.log", "-Xlog:all=off:file=./gc.log",
                "-Xlog:disable")) {
            assertThrows(IllegalArgumentException.class,
                    () -> settings(Map.of("mixed.gcLog", "true", "mixed.jvmArgs", flag)), flag);
            // Without mixed.gcLog the flags are the user's own logging.
            assertEquals(List.of(flag), extraArgs(settings(Map.of("mixed.jvmArgs", flag))));
        }
        assertEquals(List.of(MixedBenchSettings.GC_LOG, "-Xlog:jit+compilation=debug:file=jit.log"),
                extraArgs(settings(Map.of("mixed.gcLog", "true",
                        "mixed.jvmArgs", "-Xlog:jit+compilation=debug:file=jit.log"))));
    }

    @Test
    void expectedOutputsCoverEveryTickWindowAndRequestedLog() {
        Map<String, Long> outputs =
                settings(Map.of("mixed.warmup", "0", "mixed.window", "20", "mixed.windows", "3")).expectedOutputs();
        assertEquals(4L, outputs.get("mixed-bench/windows.csv"));
        assertEquals(61L, outputs.get("mixed-bench/ticks.csv"));
        assertEquals(7L, outputs.get("mixed-bench/boundaries.csv"));
        assertTrue(outputs.containsKey("vanadium/results/mixed-bench-*.json"));
        assertFalse(outputs.containsKey("gc.log"));
        assertEquals(1L, settings(Map.of("mixed.gcLog", "true")).expectedOutputs().get("gc.log"));
    }

    @Test
    void rejectsInvalidValuesBeforeLaunch() {
        assertRejected("mixed.mode", "off");
        assertRejected("mixed.window", "0");
        assertRejected("mixed.players", "eight");
        assertRejected("mixed.sprint", "yes");
        assertRejected("mixed.heap", "4");
        assertRejected("mixed.gcLog", "1");
        assertRejected("mixed.jfrLead", "-1");
        // No lead would start JFR inside the first window's first gap.
        assertRejected("mixed.jfrLead", "0");
    }

    private static void assertRejected(String name, String value) {
        assertThrows(IllegalArgumentException.class, () -> settings(Map.of(name, value)), name + "=" + value);
    }
}
