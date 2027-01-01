package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Test mods and their run tasks share one definition; none of these jars enters the release. Launch values that depend
 * on {@code -P} properties are resolved by {@link LiveLaunch}.
 */
public enum LiveFixture {
    INTEGRATION("integration", "integration", "integration-checks", "integrationChecksJar", List.of(), null),
    FEATURE_BENCH("featureBench", "featurebench", "feature-bench", "featureBenchJar", List.of(), null),
    MIXED_BENCH("mixedBench", "mixedbench", "mixed-bench", "mixedBenchJar", List.of(),
            "Manual realistic whole-server benchmark (one mode per run; see docs/src/content/docs/profiling.mdx)"),
    CROWD_BENCH("crowdBench", "crowdbench", "crowd-bench", "crowdBenchJar", List.of(),
            "Manual benchmark of many connected players and mobs in one small area "
                    + "(see docs/src/content/docs/profiling.mdx)"),
    COLD_EXPLOSION("coldExplosion", "coldexplosion", "cold-explosion", "coldExplosionJar",
            List.of("cold-explosion.mixins.json"),
            "Manual first-explosion (cold first use) benchmark "
                    + "(one arm per run; see docs/src/content/docs/profiling.mdx)");

    private final String runName;
    private final String packageDirectory;
    private final String modName;
    private final String jarTask;
    private final List<String> resources;
    private final @Nullable String description;

    LiveFixture(String runName, String packageDirectory, String modName, String jarTask, List<String> resources,
                @Nullable String description) {
        this.runName = runName;
        this.packageDirectory = packageDirectory;
        this.modName = modName;
        this.jarTask = jarTask;
        this.resources = resources;
        this.description = description;
    }

    /** The name of Loom's run configuration, and the mode that the fixture's server passes. */
    public String runName() {
        return this.runName;
    }

    /** Where its classes are, below {@code com/synsenetwork/vanadium}. */
    public String packageDirectory() {
        return this.packageDirectory;
    }

    public String jarTask() {
        return this.jarTask;
    }

    public String jarName() {
        return this.modName + ".jar";
    }

    /** Its {@code fabric.mod.json} among the test resources. */
    public String descriptor() {
        return this.modName + ".fabric.mod.json";
    }

    /** Test resources that its jar has as well. */
    public List<String> resources() {
        return this.resources;
    }

    public String runTask() {
        return "run" + Character.toUpperCase(this.runName.charAt(0)) + this.runName.substring(1);
    }

    /** Only the integration suite is routine verification; the others are opt-in benchmarks. */
    public String group() {
        return this == INTEGRATION ? "verification" : "benchmark";
    }

    /** Overrides Loom's generic description of the run task; null keeps it. */
    public @Nullable String description() {
        return this.description;
    }
}
