package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * Test mods and their run tasks share one definition; none of these jars enters the release. Launch values that depend
 * on {@code -P} properties are resolved by {@link LiveLaunch}.
 */
public enum LiveFixture {
    INTEGRATION("integration", null),
    FEATURE_BENCH("featureBench", null),
    MIXED_BENCH("mixedBench",
            "Manual realistic whole-server benchmark (one mode per run; see docs/src/content/docs/profiling.mdx)"),
    CROWD_BENCH("crowdBench", "Manual benchmark of many connected players and mobs in one small area "
            + "(see docs/src/content/docs/profiling.mdx)"),
    HUB_BENCH("hubBench", "Manual benchmark of a crowded hub with one slow mob and an explorer"),
    TERRAIN("terrain", "Check generation, light and reloads in a normal Overworld without clients");

    private final String runName;
    private final @Nullable String description;

    LiveFixture(String runName, @Nullable String description) {
        this.runName = runName;
        this.description = description;
    }

    /** Those of one mod, which share only the integration suite's name. */
    public static List<LiveFixture> of(ModBuild build) {
        return switch (build) {
            case V2 -> List.of(INTEGRATION, FEATURE_BENCH, MIXED_BENCH, CROWD_BENCH);
            case V3 -> List.of(INTEGRATION, HUB_BENCH, TERRAIN);
        };
    }

    /** The name of Loom's run configuration, and the mode that the fixture's server passes. */
    public String runName() {
        return this.runName;
    }

    public String runTask() {
        return "run" + Character.toUpperCase(this.runName.charAt(0)) + this.runName.substring(1);
    }

    public String jarTask() {
        return this.runName + "Jar";
    }

    /** Where its classes are, below {@code com/synsenetwork/vanadium}: {@code mixedbench}. */
    public String packageDirectory() {
        return this.runName.toLowerCase(Locale.ROOT);
    }

    /** What the names of its jar and of its test resources begin with: {@code mixed-bench}. */
    public String modName() {
        return this.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** Only the integration suite is routine verification; the terrain checks and the benchmarks are opt-in. */
    public String group() {
        return switch (this) {
            case INTEGRATION, TERRAIN -> "verification";
            case FEATURE_BENCH, MIXED_BENCH, CROWD_BENCH, HUB_BENCH -> "benchmark";
        };
    }

    /** Overrides Loom's generic description of the run task; null keeps it. */
    public @Nullable String description() {
        return this.description;
    }
}
