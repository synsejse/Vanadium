package com.synsenetwork.vanadium.config;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DeveloperPropertiesTest {
    private final List<String> warnings = new ArrayList<>();

    @Test
    void validValuesApplyWithoutWarning() {
        assertEquals(500, this.integer(null));
        assertEquals(250, this.integer("250"));
        assertEquals(0, this.integer(" 0 "));
        assertEquals(1_000_000, this.integer("1000000"));
        assertEquals(List.of(), this.warnings);
    }

    private long integer(@Nullable String text) {
        return DeveloperProperties.integer("vanadium.test", 500, 0, 1_000_000, text, this.warnings::add);
    }

    @Test
    void invalidValuesWarnAndKeepTheDefault() {
        for (String text : List.of("", "fast", "2.5", "NaN", "Infinity", "-1", "1000001", "99999999999999999999")) {
            this.warnings.clear();
            assertEquals(500, this.integer(text), "'" + text + "'");
            assertEquals(1, this.warnings.size(), "'" + text + "'");
            String warning = this.warnings.getFirst();
            assertTrue(warning.contains("vanadium.test") && warning.contains("500"), warning);
        }
    }
}
