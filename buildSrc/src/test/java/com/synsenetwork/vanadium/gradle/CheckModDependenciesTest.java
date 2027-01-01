package com.synsenetwork.vanadium.gradle;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class CheckModDependenciesTest {
    private static final String MANIFEST = """
            {
              "schemaVersion": 1,
              "version": "${version}",
              "depends": { "fabricloader": ">=0.20.1", "minecraft": "26.3", "lithium": ">=0.26.2", "java": ">=25" }
            }
            """;

    @Test
    void matchingConstraintsPass() {
        assertEquals(List.of(), CheckModDependencies.drift(MANIFEST,
                Map.of("fabricloader", ">=0.20.1", "minecraft", "26.3", "java", ">=25")));
    }

    @Test
    void driftedAndMissingConstraintsAreReported() {
        Map<String, String> pins = new LinkedHashMap<>();
        pins.put("lithium", ">=0.26.3");
        pins.put("c2me", ">=0.4.2-alpha.0.116");
        pins.put("minecraft", "26.3");
        assertEquals(List.of("depends.lithium is \">=0.26.2\", expected \">=0.26.3\"",
                        "depends.c2me is missing, expected \">=0.4.2-alpha.0.116\""),
                CheckModDependencies.drift(MANIFEST, pins));
    }
}
