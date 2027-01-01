package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.function.Function;

/**
 * Which of the two mods a Gradle invocation builds, chosen with {@code -Pvanadium.v3}. They share the repository and a
 * few packages, but no build output, so that either can be built without touching the other's jars.
 */
public enum ModBuild {
    V2("mod_version", "src/main", "src/test"),
    V3("v3_mod_version", "src/v3", "src/v3Test");

    private static final String PROPERTY = "vanadium.v3";

    private final String versionProperty;
    private final String mainDirectory;
    private final String testDirectory;

    ModBuild(String versionProperty, String mainDirectory, String testDirectory) {
        this.versionProperty = versionProperty;
        this.mainDirectory = mainDirectory;
        this.testDirectory = testDirectory;
    }

    /** @param property gives a {@code -P} property by its name, or null */
    public static ModBuild of(Function<String, @Nullable String> property) {
        return new StrictProperties(property).flag(PROPERTY, false) ? V3 : V2;
    }

    /** The name of the property in {@code gradle.properties} that has the mod's version. */
    public String versionProperty() {
        return this.versionProperty;
    }

    /** Has the mod's {@code java} and {@code resources}, relative to the project. */
    public String mainDirectory() {
        return this.mainDirectory;
    }

    /** Has the {@code java} and {@code resources} of its tests and live fixtures, relative to the project. */
    public String testDirectory() {
        return this.testDirectory;
    }
}
