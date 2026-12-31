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
        assertEquals("sham", properties.choice("cold.arm", "sham", List.of("sham", "load")));
        assertEquals(8, properties.integer("cold.blasts", 8, 2, 11));
        assertNull(properties.optionalInteger("mixed.c2me", 1, 1_024));
        assertTrue(properties.flag("mixed.parallelSpawning", true));
        assertEquals("4g", properties.heap("mixed.heap", "4g"));
        assertEquals(1, properties.factor("bench.scale", 1));
        assertEquals(Map.of(), properties.assignments("crowd.options"));
        assertEquals(List.of(), properties.jvmArgs("crowd.jvmArgs"));
    }

    @Test
    void setValuesAreParsedStrictly() {
        StrictProperties properties = properties(Map.of("a", "11", "b", "false", "c", "load", "d", "1", "e", "0.02",
                "f", "carryOver=false, idleWorkers=hot", "g", " -XX:+AlwaysPreTouch  -XX:ZUncommitDelay=60 "));
        assertEquals(11, properties.integer("a", 8, 2, 11));
        assertFalse(properties.flag("b", true));
        assertEquals("load", properties.choice("c", "sham", List.of("sham", "load")));
        assertEquals(1, properties.optionalInteger("d", 1, 1_024));
        assertEquals(0.02, properties.factor("e", 1));
        assertEquals(Map.of("carryOver", "false", "idleWorkers", "hot"), properties.assignments("f"));
        assertEquals(List.of("-XX:+AlwaysPreTouch", "-XX:ZUncommitDelay=60"), properties.jvmArgs("g"));
    }

    @Test
    void keepsWhatItHasRead() {
        StrictProperties properties = properties(Map.of("cold.blasts", "4", "cold.workers", "2"));
        properties.integer("cold.blasts", 8, 2, 11);
        properties.flag("cold.classLog", false);
        properties.optionalInteger("mixed.c2me", 1, 1_024);
        assertEquals(Map.of("cold.blasts", "4", "cold.classLog", "false"), properties.values());
    }

    @Test
    void invalidValuesAreRefused() {
        assertRefused("cold.blasts must be an integer in 2..11, not '12'",
                () -> properties(Map.of("cold.blasts", "12")).integer("cold.blasts", 8, 2, 11));
        assertRefused("mixed.c2me must be an integer in 1..1024, not 'x'",
                () -> properties(Map.of("mixed.c2me", "x")).optionalInteger("mixed.c2me", 1, 1_024));
        assertRefused("mixed.sprint must be true or false, not 'True'",
                () -> properties(Map.of("mixed.sprint", "True")).flag("mixed.sprint", false));
        assertRefused("cold.arm must be one of [sham, load], not 'tnt'",
                () -> properties(Map.of("cold.arm", "tnt")).choice("cold.arm", "sham", List.of("sham", "load")));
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
