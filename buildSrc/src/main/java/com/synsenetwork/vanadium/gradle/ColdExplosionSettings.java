package com.synsenetwork.vanadium.gradle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code -Pcold.*} properties of the manual cold-first-use explosion benchmark. One invocation runs one arm in a fresh
 * world and JVM; compare arms by alternating invocations (see docs/src/content/docs/profiling.mdx).
 */
final class ColdExplosionSettings {
    /** Every loaded class with its JVM uptime in nanoseconds ({@code [<n>ns] <class> source: ...}). */
    static final String CLASS_LOG = "-Xlog:class+load=info:file=class-load.log:uptimenanos";

    /** Ticks that a run records besides those between its blasts. */
    private static final int FIXED_TICKS = 300;

    private ColdExplosionSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        // What arena 0 does before the measured blasts: nothing, one creeper blast, or a load-only control.
        String arm = properties.choice("cold.arm", "sham", List.of("sham", "warmup", "load"));
        // Arenas 1..N; the first blast is the comparison, the rest are warm in every arm.
        int blasts = properties.integer("cold.blasts", 8, 2, 11);
        // Ticks from one blast to the next.
        int spacing = properties.integer("cold.spacing", 100, 60, 1_200);
        // AI cows in the pen, so the entity wave is large enough to use workers; 0 leaves a tiny wave.
        properties.integer("cold.filler", 200, 0, 400);

        List<String> jvmArgs = new ArrayList<>(FixtureSettings.jvmArgs("2g"));
        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("cold-explosion/blasts.csv", 1L + blasts + (arm.equals("warmup") ? 1 : 0));
        outputs.put("cold-explosion/ticks.csv", 2L + FIXED_TICKS + (blasts - 1L) * spacing);
        outputs.put("vanadium/results/cold-explosion-*.json", 1L);
        // On the JVM-uptime clock of ticks.csv.
        if (properties.flag("cold.classLog", false)) {
            jvmArgs.add(CLASS_LOG);
            outputs.put("class-load.log", 1L);
            outputs.put("cold-explosion/blast-classes.csv", 1L);
        }
        return new FixtureSettings(10, jvmArgs, serverSettings(properties), outputs);
    }

    private static ServerSettings serverSettings(StrictProperties properties) {
        Map<String, String> server = Map.of("difficulty", "normal", "view-distance", "8", "simulation-distance", "6");

        // Serial runs have the same blasts off the parallel entity wave; structural mixins stay.
        String mode = properties.choice("cold.mode", "enabled", List.of("enabled", "serial"));
        Map<String, String> vanadium = new LinkedHashMap<>();
        vanadium.put("enabled", String.valueOf(mode.equals("enabled")));
        vanadium.put("workers", String.valueOf(properties.integer("cold.workers", 0, 0, 1_024)));
        vanadium.put("isolation", "2");
        return new ServerSettings(server, vanadium, null);
    }
}
