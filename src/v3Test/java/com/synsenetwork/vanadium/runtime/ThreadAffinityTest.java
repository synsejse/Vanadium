package com.synsenetwork.vanadium.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What it asks for before it calls anything. {@link NumaPlacementTest} has the real calls. */
final class ThreadAffinityTest {
    private static String refusal(String system, String architecture, boolean nativeAccess) {
        return assertThrows(IllegalStateException.class,
                () -> ThreadAffinity.requireSupport(system, architecture, nativeAccess)).getMessage();
    }

    @Test
    void namesTheFlagThatIsMissing() {
        assertTrue(refusal("Linux", "amd64", false).contains("--enable-native-access=ALL-UNNAMED"));
        assertDoesNotThrow(() -> ThreadAffinity.requireSupport("Linux", "amd64", true));
    }

    @Test
    void refusesOtherPlatforms() {
        assertTrue(refusal("Windows 11", "amd64", true).contains("Windows 11"));
        assertTrue(refusal("Linux", "aarch64", true).contains("aarch64"));
    }
}
