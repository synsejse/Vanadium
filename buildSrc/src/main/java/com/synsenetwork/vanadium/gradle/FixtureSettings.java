package com.synsenetwork.vanadium.gradle;

import java.util.List;
import java.util.Map;

/** What the {@code -P} properties of one fixture come to: how its server starts, and what a passing run leaves. */
interface FixtureSettings {
    /** A run that takes longer is stopped and fails. */
    long timeoutMinutes();

    List<String> jvmArgs();

    /** For the fixture itself, in the server's JVM. */
    Map<String, String> systemProperties();

    LiveSettings liveSettings();

    /**
     * Run-relative files that a passing run leaves, with their minimum line counts (header plus rows). A {@code *}
     * matches within one directory level.
     */
    Map<String, Long> expectedOutputs();

    /** Parts of the error lines that the fixture provokes: the log must have each of them, and no other error. */
    default List<String> expectedErrors() {
        return List.of();
    }
}
