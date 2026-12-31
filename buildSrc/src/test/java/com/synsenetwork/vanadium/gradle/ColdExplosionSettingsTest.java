package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ColdExplosionSettingsTest {
    private static ColdExplosionSettings settings(Map<String, String> properties) {
        return new ColdExplosionSettings(properties::get);
    }

    @Test
    void defaultsDescribeAnEnabledShamArmWithoutClassLogging() {
        ColdExplosionSettings settings = settings(Map.of());
        assertEquals("sham", settings.systemProperties().get("vanadium.cold.arm"));
        assertEquals("8", settings.systemProperties().get("vanadium.cold.blasts"));
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), settings.jvmArgs());
        assertEquals("true", settings.liveSettings().vanadium().get("enabled"));
        assertEquals("0", settings.liveSettings().vanadium().get("workers"));
        assertEquals(1L + 8, settings.expectedOutputs().get("cold-explosion/blasts.csv"));
        assertFalse(settings.expectedOutputs().containsKey("class-load.log"));
    }

    @Test
    void armsDifferOnlyInTheArmAndTheWarmupBlastRow() {
        ColdExplosionSettings sham = settings(Map.of("cold.blasts", "4"));
        ColdExplosionSettings warmup = settings(Map.of("cold.blasts", "4", "cold.arm", "warmup"));
        assertEquals(sham.liveSettings(), warmup.liveSettings());
        assertEquals(sham.jvmArgs(), warmup.jvmArgs());

        Map<String, String> expected = new HashMap<>(sham.systemProperties());
        expected.put("vanadium.cold.arm", "warmup");
        assertEquals(expected, warmup.systemProperties());
        assertEquals(6L, warmup.expectedOutputs().get("cold-explosion/blasts.csv"));
        assertEquals("false", settings(Map.of("cold.mode", "serial")).liveSettings().vanadium().get("enabled"));
    }

    @Test
    void classLoggingAddsTheUptimeDecoratedLogAndItsOutputs() {
        ColdExplosionSettings settings = settings(Map.of("cold.classLog", "true", "cold.arm", "load"));
        assertTrue(settings.jvmArgs().contains(ColdExplosionSettings.CLASS_LOG));
        assertTrue(settings.jvmArgs().getLast().endsWith(":uptimenanos"));
        assertEquals(1L, settings.expectedOutputs().get("cold-explosion/blast-classes.csv"));
        assertEquals(1L, settings.expectedOutputs().get("class-load.log"));
    }

    @Test
    void invalidValuesAreRejectedBeforeLaunch() {
        assertRejected("cold.arm", "tnt");
        assertRejected("cold.blasts", "12");
        assertRejected("cold.blasts", "1");
        assertRejected("cold.spacing", "30");
        assertRejected("cold.classLog", "yes");
        assertRejected("cold.mode", "off");
    }

    private static void assertRejected(String name, String value) {
        assertThrows(IllegalArgumentException.class, () -> settings(Map.of(name, value)), name + "=" + value);
    }
}
