package com.synsenetwork.vanadium.gradle;

import java.util.LinkedHashMap;
import java.util.Map;

/** {@code -Pbench.*} properties of the paired feature benchmark. */
final class FeatureBenchSettings {
    private FeatureBenchSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        if (properties.flag("live.jfr", false)) {
            throw new IllegalArgumentException(
                    "live.jfr would record the timing samples; bench.jfr records each case after them");
        }

        properties.integer("bench.workers", 4, 1, 1_024);
        properties.factor("bench.scale", 1);
        // A regex over case names; empty selects every case.
        properties.text("bench.filter", "");
        int rounds = properties.integer("bench.rounds", 12, 0, 1_000_000);

        // At least one selected case, each with an AB/BA pair per round.
        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("feature-bench/samples.csv", 1 + 2L * rounds);
        outputs.put("vanadium/results/feature-bench-*.json", 1L);
        // One recording per case and arm, taken after the timing samples.
        if (properties.flag("bench.jfr", true)) {
            outputs.put("feature-bench/*-off.jfr", 1L);
            outputs.put("feature-bench/*-on.jfr", 1L);
        }

        // Cases run for minutes without ticking the server.
        ServerSettings server = ServerSettings.small(Map.of("max-tick-time", "-1"));
        return new FixtureSettings(20, FixtureSettings.jvmArgs("2g"), server, outputs);
    }
}
