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
    }

    @Test
    void setValuesAreParsedStrictly() {
        StrictProperties properties = properties(Map.of("a", "11", "b", "false", "c", "load", "d", "1"));
        assertEquals(11, properties.integer("a", 8, 2, 11));
        assertFalse(properties.flag("b", true));
        assertEquals("load", properties.choice("c", "sham", List.of("sham", "load")));
        assertEquals(1, properties.optionalInteger("d", 1, 1_024));
    }

    @Test
    void invalidValuesKeepTheirMessages() {
        assertRefused("cold.blasts must be an integer in 2..11, not '12'",
                () -> properties(Map.of("cold.blasts", "12")).integer("cold.blasts", 8, 2, 11));
        assertRefused("mixed.c2me must be an integer in 1..1024, not 'x'",
                () -> properties(Map.of("mixed.c2me", "x")).optionalInteger("mixed.c2me", 1, 1_024));
        assertRefused("mixed.sprint must be true or false, not 'True'",
                () -> properties(Map.of("mixed.sprint", "True")).flag("mixed.sprint", false));
        assertRefused("mixed.mode must be one of [enabled, serial], not 'off'",
                () -> new MixedBenchSettings(Map.of("mixed.mode", "off")::get));
        assertRefused("cold.arm must be one of [sham, warmup, load], not 'tnt'",
                () -> new ColdExplosionSettings(Map.of("cold.arm", "tnt")::get));
    }
}
