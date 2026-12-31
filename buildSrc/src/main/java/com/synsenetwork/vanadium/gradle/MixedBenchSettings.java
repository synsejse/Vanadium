package com.synsenetwork.vanadium.gradle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code -Pmixed.*} properties of the manual mixed whole-server benchmark. One invocation measures one mode in a fresh
 * world and JVM; compare modes by alternating invocations.
 */
final class MixedBenchSettings {
    /**
     * Every GC and safepoint message, unrotated. {@code uptimenanos} is the clock of {@code mixed-bench/ticks.csv}
     * ({@code end_uptime_ns}); {@code time} gives wall-clock time for matching JFR in Mission Control.
     */
    static final String GC_LOG = "-Xlog:gc*,safepoint:file=gc.log:time,uptime,uptimenanos,level,tags:filecount=0";

    /** Measured ticks are allowed half speed (10 TPS) before the run is killed. */
    private static final int SLOWEST_TICKS_PER_MINUTE = 600;

    private MixedBenchSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        int players = properties.integer("mixed.players", 8, 1, 64);
        properties.integer("mixed.bases", 4, 1, 16);
        // Long enough for an explorer's first round trip (≈1,370 ticks), which generates its view corridor.
        int warmupTicks = properties.integer("mixed.warmup", 1_600, 0, 1_000_000);
        int windowTicks = properties.integer("mixed.window", 1_200, 20, 1_000_000);
        int windows = properties.integer("mixed.windows", 5, 1, 1_000);
        properties.flag("mixed.sprint", false);
        // Ticks of JFR before the first window, so that starting the recording is not measured: with no lead it would
        // fall inside the first window's first completion gap.
        properties.integer("mixed.jfrLead", 200, 1, 1_000_000);
        long ticks = warmupTicks + (long) windowTicks * windows;

        List<String> jvmArgs = new ArrayList<>(FixtureSettings.jvmArgs(properties.heap("mixed.heap", "4g")));
        // Line counts are lower bounds: readiness adds ticks, and jfr_start a boundary.
        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("mixed-bench/windows.csv", 1L + windows);
        outputs.put("mixed-bench/ticks.csv", 1 + ticks);
        outputs.put("mixed-bench/boundaries.csv", 4L + windows);
        outputs.put("mixed-bench/threads.csv", 2L);
        outputs.put("mixed-bench/entities.csv", 2L);
        outputs.put("vanadium/results/mixed-bench-*.json", 1L);
        if (properties.flag("mixed.gcLog", false)) {
            jvmArgs.add(GC_LOG);
            outputs.put("gc.log", 1L);
        }
        jvmArgs.addAll(properties.jvmArgs("mixed.jvmArgs"));

        // Setup and readiness take minutes.
        long timeoutMinutes = 15 + ticks / SLOWEST_TICKS_PER_MINUTE;
        return new FixtureSettings(timeoutMinutes, jvmArgs, serverSettings(properties, players), outputs);
    }

    private static ServerSettings serverSettings(StrictProperties properties, int players) {
        Map<String, String> server = new LinkedHashMap<>();
        server.put("level-type", "minecraft:normal");
        server.put("difficulty", "normal");
        server.put("view-distance", String.valueOf(properties.integer("mixed.viewDistance", 8, 3, 32)));
        server.put("simulation-distance", String.valueOf(properties.integer("mixed.simulationDistance", 6, 3, 32)));
        server.put("max-players", String.valueOf(players));
        // A stalled tick (or setup) ends the run after five minutes with vanilla's crash report and full thread dump.
        server.put("max-tick-time", "300000");
        // The simulated clients follow terrain height; vanilla's floating check is not part of the workload.
        server.put("allow-flight", "true");

        // Structural mixins stay in a serial run, so it is not a no-mod control.
        boolean enabled = properties.choice("mixed.mode", "enabled", List.of("enabled", "serial")).equals("enabled");
        boolean parallelSpawning = properties.flag("mixed.parallelSpawning", true);
        if (!enabled && !parallelSpawning) {
            throw new IllegalArgumentException(
                    "mixed.parallelSpawning=false needs mixed.mode=enabled (serial mode disables it already)");
        }

        Map<String, String> vanadium = new LinkedHashMap<>();
        vanadium.put("enabled", String.valueOf(enabled));
        vanadium.put("workers", String.valueOf(properties.integer("mixed.workers", 0, 0, 1_024)));
        vanadium.put("isolation", String.valueOf(properties.integer("mixed.isolation", 2, 1, 16)));
        // Written only when set, so default runs keep the configuration that earlier results were measured with.
        if (!parallelSpawning) {
            vanadium.put("parallelSpawning", "false");
        }
        return new ServerSettings(server, vanadium, properties.optionalInteger("mixed.c2me", 1, 1_024));
    }
}
