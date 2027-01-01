package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ColdExplosionSettingsTest {
    private static FixtureSettings settings(Map<String, String> properties) {
        return ColdExplosionSettings.of(new StrictProperties(properties::get));
    }

    @Test
    void defaultsDescribeAnEnabledRunWithoutClassLogging() {
        FixtureSettings settings = settings(Map.of());
        assertEquals(List.of("-Xms2g", "-Xmx2g", "-XX:+UseZGC"), settings.jvmArgs());
        assertEquals(Map.of("enabled", "true", "workers", "0", "isolation", "2"), settings.serverSettings().vanadium());
        assertFalse(settings.outputs().containsKey("class-load.log"));
        assertEquals("false", settings(Map.of("cold.mode", "serial")).serverSettings().vanadium().get("enabled"));
    }

    @Test
    void armsStartAlikeAndDifferInTheWarmupBlastRow() {
        FixtureSettings sham = settings(Map.of("cold.blasts", "4"));
        FixtureSettings warmup = settings(Map.of("cold.blasts", "4", "cold.arm", "warmup"));
        assertEquals(sham.serverSettings(), warmup.serverSettings());
        assertEquals(sham.jvmArgs(), warmup.jvmArgs());
        assertEquals(5L, sham.outputs().get("cold-explosion/blasts.csv"));
        assertEquals(6L, warmup.outputs().get("cold-explosion/blasts.csv"));
    }

    @Test
    void classLoggingAddsTheLogAndItsOutputs() {
        FixtureSettings settings = settings(Map.of("cold.classLog", "true"));
        assertTrue(settings.jvmArgs().contains(ColdExplosionSettings.CLASS_LOG));
        assertEquals(1L, settings.outputs().get("cold-explosion/blast-classes.csv"));
        assertEquals(1L, settings.outputs().get("class-load.log"));
    }
}
