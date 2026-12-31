package com.synsenetwork.vanadium.gradle;

import java.io.Serializable;
import java.util.List;
import java.util.Map;

/**
 * What the {@code -P} properties of one fixture come to: how its server starts, and what a passing run leaves.
 *
 * @param timeoutMinutes a run that takes longer is stopped and fails
 * @param outputs        run-relative files that a passing run leaves, with their minimum line counts (header plus
 *                       rows); a {@code *} matches within one directory level
 * @param expectedErrors parts of the error lines that the fixture provokes: the log must have each of them, and no
 *                       other error
 */
public record FixtureSettings(long timeoutMinutes, List<String> jvmArgs, ServerSettings serverSettings,
                              Map<String, Long> outputs, List<String> expectedErrors) implements Serializable {
    /** Of a fixture that provokes no errors. */
    FixtureSettings(long timeoutMinutes, List<String> jvmArgs, ServerSettings serverSettings,
                    Map<String, Long> outputs) {
        this(timeoutMinutes, jvmArgs, serverSettings, outputs, List.of());
    }

    /** A heap that doesn't grow, and the only supported collector: generational ZGC, the only ZGC mode on Java 25. */
    static List<String> jvmArgs(String heap) {
        return List.of("-Xms" + heap, "-Xmx" + heap, "-XX:+UseZGC");
    }
}
