package com.synsenetwork.vanadium.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ZgcCheckTest {
    private final List<String> warnings = new ArrayList<>();

    @Test
    void zgcIsFine() {
        ZgcCheck.warnIfNotZgc(List.of("ZGC Minor Cycles", "ZGC Major Pauses"), this.warnings::add);
        assertEquals(List.of(), this.warnings);
    }

    @Test
    void anotherCollectorIsNamed() {
        ZgcCheck.warnIfNotZgc(List.of("G1 Young Generation", "G1 Old Generation"), this.warnings::add);
        assertEquals(1, this.warnings.size());
        assertTrue(this.warnings.getFirst().contains("G1 Young Generation"));
        assertTrue(this.warnings.getFirst().contains("-XX:+UseZGC"));
    }
}
