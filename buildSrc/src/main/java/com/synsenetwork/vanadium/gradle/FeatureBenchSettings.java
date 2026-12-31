package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * {@code -Pbench.*} properties of the paired feature benchmark. The fixture reads workers, scale and filter itself;
 * rounds and JFR are validated here because they decide which outputs a passing run leaves.
 */
final class FeatureBenchSettings implements FixtureSettings {
    private final String workers;
    private final int rounds;
    private final String scale;

    /** A regex over case names; empty selects every case. */
    private final String filter;

    /** One recording per case and arm, taken after the timing samples. */
    private final boolean jfr;

    FeatureBenchSettings(Function<String, @Nullable String> property) {
        StrictProperties properties = new StrictProperties(property);
        this.workers = properties.text("bench.workers", "4");
        this.rounds = properties.integer("bench.rounds", 12, 0, 1_000_000);
        this.scale = properties.text("bench.scale", "1");
        this.filter = properties.text("bench.filter", "");
        this.jfr = properties.flag("bench.jfr", true);
        if (properties.flag("live.jfr", false)) {
            throw new IllegalArgumentException(
                    "live.jfr would record the timing samples; bench.jfr records each case after them");
        }
    }

    @Override
    public long timeoutMinutes() {
        return 20;
    }

    @Override
    public List<String> jvmArgs() {
        return LiveLaunch.SMALL_JVM;
    }

    @Override
    public Map<String, String> systemProperties() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("vanadium.bench.workers", this.workers);
        properties.put("vanadium.bench.rounds", String.valueOf(this.rounds));
        properties.put("vanadium.bench.scale", this.scale);
        properties.put("vanadium.bench.filter", this.filter);
        properties.put("vanadium.bench.jfr", String.valueOf(this.jfr));
        return properties;
    }

    @Override
    public LiveSettings liveSettings() {
        // Cases run for minutes without ticking the server.
        return LiveSettings.small(Map.of("max-tick-time", "-1"));
    }

    /** At least one selected case, each with an AB/BA pair per round. */
    @Override
    public Map<String, Long> expectedOutputs() {
        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("feature-bench/samples.csv", 1 + 2L * this.rounds);
        outputs.put("vanadium/results/feature-bench-*.json", 1L);
        if (this.jfr) {
            outputs.put("feature-bench/*-off.jfr", 1L);
            outputs.put("feature-bench/*-on.jfr", 1L);
        }
        return outputs;
    }
}
