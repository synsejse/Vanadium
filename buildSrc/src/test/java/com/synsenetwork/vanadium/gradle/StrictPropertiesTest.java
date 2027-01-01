package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class StrictPropertiesTest {
    private static StrictProperties properties(Map<String, String> values) {
        return new StrictProperties(values::get);
    }

    private static void assertRefused(String message, Executable read) {
        assertEquals(message, assertThrows(IllegalArgumentException.class, read).getMessage());
    }

    @Test
    void unsetPropertiesTakeTheirDefaults() {
        StrictProperties properties = properties(Map.of());
        assertEquals("enabled", properties.choice("mixed.mode", "enabled", List.of("enabled", "serial")));
        assertEquals(24, properties.integer("crowd.radius", 24, 4, 128));
        assertNull(properties.optionalInteger("mixed.c2me", 1, 1_024));
        assertTrue(properties.flag("mixed.parallelSpawning", true));
        assertEquals("4g", properties.heap("mixed.heap", "4g"));
        assertEquals(1, properties.factor("bench.scale", 1));
        assertEquals(Map.of(), properties.assignments("crowd.options"));
        assertEquals(List.of(), properties.jvmArgs("crowd.jvmArgs"));
    }

    @Test
    void setValuesAreParsedStrictly() {
        StrictProperties properties = properties(Map.of("a", "11", "b", "false", "c", "serial", "d", "1", "e", "0.02",
                "f", "carryOver=false, idleWorkers=hot", "g", " -XX:+AlwaysPreTouch  -XX:ZUncommitDelay=60 "));
        assertEquals(11, properties.integer("a", 8, 2, 11));
        assertFalse(properties.flag("b", true));
        assertEquals("serial", properties.choice("c", "enabled", List.of("enabled", "serial")));
        assertEquals(1, properties.optionalInteger("d", 1, 1_024));
        assertEquals(0.02, properties.factor("e", 1));
        assertEquals(Map.of("carryOver", "false", "idleWorkers", "hot"), properties.assignments("f"));
        assertEquals(List.of("-XX:+AlwaysPreTouch", "-XX:ZUncommitDelay=60"), properties.jvmArgs("g"));
    }

    @Test
    void keepsWhatItHasRead() {
        StrictProperties properties = properties(Map.of("crowd.radius", "4", "crowd.mobs", "2"));
        properties.integer("crowd.radius", 24, 4, 128);
        properties.flag("mixed.gcLog", false);
        properties.optionalInteger("mixed.c2me", 1, 1_024);
        assertEquals(Map.of("crowd.radius", "4", "mixed.gcLog", "false"), properties.values());
    }

    @Test
    void aHeapStaysWithinItsLimitsInEitherUnit() {
        for (String size : List.of("1g", "1024m", "6144M", "64G", "65536m")) {
            assertEquals(size, properties(Map.of("hub.heap", size)).heap("hub.heap", "3g", 1, 64));
        }
        for (String size : List.of("1023m", "65g", "65537m", "99999999999999999999g")) {
            assertRefused("hub.heap must be in 1g..64g, not '" + size + "'",
                    () -> properties(Map.of("hub.heap", size)).heap("hub.heap", "3g", 1, 64));
        }
        assertRefused("hub.heap must look like 4g or 6144m, not '3'",
                () -> properties(Map.of("hub.heap", "3")).heap("hub.heap", "3g", 1, 64));
    }

    @Test
    void invalidValuesAreRefused() {
        assertRefused("crowd.radius must be an integer in 4..128, not '129'",
                () -> properties(Map.of("crowd.radius", "129")).integer("crowd.radius", 24, 4, 128));
        assertRefused("mixed.c2me must be an integer in 1..1024, not 'x'",
                () -> properties(Map.of("mixed.c2me", "x")).optionalInteger("mixed.c2me", 1, 1_024));
        assertRefused("mixed.sprint must be true or false, not 'True'",
                () -> properties(Map.of("mixed.sprint", "True")).flag("mixed.sprint", false));
        assertRefused("mixed.mode must be one of [enabled, serial], not 'off'", () ->
                properties(Map.of("mixed.mode", "off")).choice("mixed.mode", "enabled", List.of("enabled", "serial")));
        assertRefused("mixed.heap must look like 4g or 6144m, not '4'",
                () -> properties(Map.of("mixed.heap", "4")).heap("mixed.heap", "4g"));
        assertRefused("bench.scale must be a number above 0, not '0'",
                () -> properties(Map.of("bench.scale", "0")).factor("bench.scale", 1));
        assertRefused("crowd.options must look like key=value,key=value, not 'carryOver'",
                () -> properties(Map.of("crowd.options", "carryOver")).assignments("crowd.options"));
        // A second collector would make the JVM refuse to start, and no collector would mean G1.
        for (String flag : List.of("-XX:+UseG1GC", "-XX:-UseZGC")) {
            assertRefused("crowd.jvmArgs must not select a collector ('" + flag + "'); every run uses ZGC",
                    () -> properties(Map.of("crowd.jvmArgs", "-XX:+AlwaysPreTouch " + flag)).jvmArgs("crowd.jvmArgs"));
        }
    }
}
