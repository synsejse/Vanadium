package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * {@code -Pcold.*} properties of the manual cold-first-use explosion benchmark, validated before launch. One
 * invocation runs one arm in a fresh world and JVM; compare arms by alternating invocations (see
 * docs/src/content/docs/profiling.mdx).
 */
final class ColdExplosionSettings implements FixtureSettings {
    /** Every loaded class with its JVM uptime in nanoseconds ({@code [<n>ns] <class> source: ...}). */
    static final String CLASS_LOG = "-Xlog:class+load=info:file=class-load.log:uptimenanos";

    /** Ticks that a run records besides those between its blasts. */
    private static final int FIXED_TICKS = 300;

    /**
     * What arena 0 does before the measured blasts: {@code sham} (nothing), {@code warmup} (one creeper blast),
     * {@code load} (load-only control).
     */
    private final String arm;

    /**
     * {@code serial} sets {@code enabled = false} (structural mixins stay): the same blasts off the parallel entity
     * wave.
     */
    private final String mode;

    /** Measured blasts (arenas 1..N); the first is the comparison, the rest are warm in every arm. */
    private final int blasts;

    /** Ticks from one blast to the next. */
    private final int spacing;

    /** AI cows in the pen, so the entity wave is large enough to use workers; 0 leaves a tiny wave. */
    private final int filler;
    private final int workers;

    /**
     * Class-load unified logging into the run's {@code class-load.log}, on the JVM-uptime clock of {@code ticks.csv}.
     */
    private final boolean classLog;

    ColdExplosionSettings(Function<String, @Nullable String> property) {
        StrictProperties properties = new StrictProperties(property);
        this.arm = properties.choice("cold.arm", "sham", List.of("sham", "warmup", "load"));
        this.mode = properties.choice("cold.mode", "enabled", List.of("enabled", "serial"));
        this.blasts = properties.integer("cold.blasts", 8, 2, 11);
        this.spacing = properties.integer("cold.spacing", 100, 60, 1_200);
        this.filler = properties.integer("cold.filler", 200, 0, 400);
        this.workers = properties.integer("cold.workers", 0, 0, 1_024);
        this.classLog = properties.flag("cold.classLog", false);
    }

    @Override
    public long timeoutMinutes() {
        return 10;
    }

    @Override
    public List<String> jvmArgs() {
        List<String> args = new ArrayList<>(LiveLaunch.SMALL_JVM);
        if (this.classLog) {
            args.add(CLASS_LOG);
        }
        return args;
    }

    @Override
    public Map<String, String> systemProperties() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("vanadium.cold.arm", this.arm);
        properties.put("vanadium.cold.mode", this.mode);
        properties.put("vanadium.cold.blasts", String.valueOf(this.blasts));
        properties.put("vanadium.cold.spacing", String.valueOf(this.spacing));
        properties.put("vanadium.cold.filler", String.valueOf(this.filler));
        properties.put("vanadium.cold.classLog", String.valueOf(this.classLog));
        return properties;
    }

    @Override
    public LiveSettings liveSettings() {
        Map<String, String> server = new LinkedHashMap<>();
        server.put("difficulty", "normal");
        server.put("view-distance", "8");
        server.put("simulation-distance", "6");

        Map<String, String> vanadium = new LinkedHashMap<>();
        vanadium.put("enabled", String.valueOf(this.mode.equals("enabled")));
        vanadium.put("workers", String.valueOf(this.workers));
        vanadium.put("isolation", "2");
        return new LiveSettings(server, vanadium, null);
    }

    @Override
    public Map<String, Long> expectedOutputs() {
        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("cold-explosion/blasts.csv", 1L + this.blasts + (this.arm.equals("warmup") ? 1 : 0));
        outputs.put("cold-explosion/ticks.csv", 2L + FIXED_TICKS + (this.blasts - 1L) * this.spacing);
        outputs.put("vanadium/results/cold-explosion-*.json", 1L);
        if (this.classLog) {
            outputs.put("class-load.log", 1L);
            outputs.put("cold-explosion/blast-classes.csv", 1L);
        }
        return outputs;
    }
}
