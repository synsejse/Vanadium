package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class ModBuildTest {
    private static ModBuild build(Map<String, String> properties) {
        return ModBuild.of(properties::get);
    }

    @Test
    void v3IsBuiltOnlyWhenAskedFor() {
        assertEquals(ModBuild.V2, build(Map.of()));
        assertEquals(ModBuild.V2, build(Map.of("vanadium.v3", "false")));
        assertEquals(ModBuild.V3, build(Map.of("vanadium.v3", "true")));
        assertThrows(IllegalArgumentException.class, () -> build(Map.of("vanadium.v3", "yes")));
    }
}
