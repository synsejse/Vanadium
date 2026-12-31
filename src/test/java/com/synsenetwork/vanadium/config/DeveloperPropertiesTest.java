package com.synsenetwork.vanadium.config;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void doublesApplyOnlyWhenFiniteAndAccepted() {
        assertEquals(0.8, this.share(null));
        assertEquals(0.5, this.share(" 0.5 "));
        assertEquals(0.0, this.share("0"));
        assertEquals(1.0, this.share("1"));
        assertEquals(0.25, this.share("2.5e-1"));
        assertEquals(List.of(), this.warnings);
        for (String text : List.of("", "fast", "NaN", "-NaN", "Infinity", "-Infinity", "-0.1", "1.01", "1e400")) {
            this.warnings.clear();
            assertEquals(0.8, this.share(text), "'" + text + "'");
            assertEquals(1, this.warnings.size(), "'" + text + "'");
            String warning = this.warnings.getFirst();
            assertTrue(warning.contains("vanadium.share") && warning.contains("0.8"), warning);
        }
    }

    private double share(@Nullable String text) {
        return DeveloperProperties.number("vanadium.share", 0.8, "a share", value -> value >= 0 && value <= 1, text,
                this.warnings::add);
    }

    @Test
    void booleansAcceptOnlyTrueOrFalse() {
        assertTrue(this.flag(null));
        assertFalse(this.flag("false"));
        assertFalse(this.flag(" FALSE "));
        assertTrue(this.flag("True"));
        assertEquals(List.of(), this.warnings);
        for (String text : List.of("", "no", "0", "off", "yes")) {
            assertTrue(this.flag(text), "'" + text + "'");
        }
        assertEquals(5, this.warnings.size(), this.warnings.toString());
        for (String warning : this.warnings) {
            assertTrue(warning.contains("vanadium.flag") && warning.contains("true or false"), warning);
        }
    }

    private boolean flag(@Nullable String text) {
        return DeveloperProperties.flag("vanadium.flag", true, text, this.warnings::add);
    }

    @Test
    void participantLimitIsAutoOrAPositiveCount() {
        for (String text : Arrays.asList(null, "", "  ", "auto", "AUTO", " Auto ")) {
            assertNull(DeveloperProperties.participantLimit("vanadium.spawnParticipants", text), "'" + text + "'");
        }
        assertEquals(4, DeveloperProperties.participantLimit("vanadium.spawnParticipants", " 4 "));
        assertEquals(1, DeveloperProperties.participantLimit("vanadium.spawnParticipants", "1"));
    }

    /** 0 could mean "no limit" or "no threads"; neither is guessed, and typos do not silently measure {@code auto}. */
    @Test
    void participantLimitRejectsZeroNegativeAndMalformedValues() {
        for (String text : List.of("0", "-1", "four", "1.5", "4x", "2147483648")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> DeveloperProperties.participantLimit("vanadium.spawnParticipants", text), "'" + text + "'");
            assertTrue(failure.getMessage().contains("vanadium.spawnParticipants"));
        }
    }

    @Test
    void eachRetiredPropertySetWarnsOnce() {
        Map<String, String> properties = Map.of(
                "vanadium.prewakeLeadMicros", "2000",
                "vanadium.idleWorkers", "hot",
                "vanadium.workerSlackSpinMicros", "250");
        DeveloperProperties.warnRetired(properties::get, this.warnings::add);
        assertEquals(2, this.warnings.size(), this.warnings.toString());
        String warning = this.warnings.getFirst();
        assertTrue(warning.startsWith("-Dvanadium.idleWorkers was removed and is ignored; set idleWorkers"), warning);
        assertEquals("-Dvanadium.prewakeLeadMicros was removed and is ignored", this.warnings.get(1));

        this.warnings.clear();
        DeveloperProperties.warnRetired(_ -> null, this.warnings::add);
        assertEquals(List.of(), this.warnings);
    }

    @Test
    void retiredPropertiesAreTheRemovedOverrides() {
        assertEquals(Set.of("vanadium.idleWorkers", "vanadium.workerSpinMicros", "vanadium.callerSpinMicros",
                "vanadium.serverSpinMicros", "vanadium.callerWakes", "vanadium.prewake", "vanadium.prewakeLeadMicros",
                "vanadium.prewakeGraceMicros"), DeveloperProperties.RETIRED.keySet());
    }
}
