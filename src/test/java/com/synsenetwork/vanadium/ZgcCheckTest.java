package com.synsenetwork.vanadium;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ZgcCheckTest {
    @Test
    void detectsZgcAndWarnsOnOtherCollectors() {
        assertTrue(ZgcCheck.isUsingZgc(
                List.of("ZGC Minor Pauses", "ZGC Major Pauses", "ZGC Minor Cycles", "ZGC Major Cycles")));
        assertFalse(ZgcCheck.isUsingZgc(List.of("G1 Young Generation", "G1 Old Generation")));
        assertFalse(ZgcCheck.isUsingZgc(List.of("PS Scavenge", "PS MarkSweep")));
        assertFalse(ZgcCheck.isUsingZgc(List.of()));

        List<String> zgcWarnings = new ArrayList<>();
        ZgcCheck.warnIfNotZgc(List.of("ZGC Minor Pauses", "ZGC Major Pauses"), zgcWarnings::add);
        assertTrue(zgcWarnings.isEmpty(), "ZGC must not emit a warning");

        List<String> g1Warnings = new ArrayList<>();
        ZgcCheck.warnIfNotZgc(List.of("G1 Young Generation", "G1 Old Generation"), g1Warnings::add);
        assertEquals(1, g1Warnings.size(), "non-ZGC must emit the startup warning banner");
        String warning = g1Warnings.getFirst();
        assertTrue(warning.contains("-XX:+UseZGC") && warning.contains("G1 Young Generation"));
    }

    @Test
    void unitTestJvmRunsWithZgc() {
        assertTrue(ZgcCheck.isUsingZgc(ZgcCheck.collectors()), "test JVM should launch with -XX:+UseZGC");
    }
}
