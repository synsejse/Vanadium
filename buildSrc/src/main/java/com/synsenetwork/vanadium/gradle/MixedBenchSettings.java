package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * {@code -Pmixed.*} properties of the manual mixed whole-server benchmark, validated before launch. One invocation
 * measures one mode in a fresh world and JVM; compare modes by alternating invocations.
 */
final class MixedBenchSettings implements FixtureSettings {
    /**
     * Every GC and safepoint message, unrotated. {@code uptimenanos} is the clock of {@code mixed-bench/ticks.csv}
     * ({@code end_uptime_ns}); {@code time} gives wall-clock time for matching JFR in Mission Control.
     */
    static final String GC_LOG = "-Xlog:gc*,safepoint:file=gc.log:time,uptime,uptimenanos,level,tags:filecount=0";

    private static final String COLLECTOR_FLAG =
            "-XX:[+-]Use(Serial|Parallel|ParallelOld|G1|Z|Shenandoah|Epsilon|ConcMarkSweep)GC";

    /** Measured ticks are allowed half speed (10 TPS) before the run is killed. */
    private static final int SLOWEST_TICKS_PER_MINUTE = 600;

    /**
     * {@code enabled} runs Vanadium normally; {@code serial} sets {@code enabled = false} (structural mixins stay; not
     * a no-mod control).
     */
    private final String mode;
    private final int players;
    private final int bases;

    /** Long enough for an explorer's first round trip (≈1,370 ticks), which generates its view corridor. */
    private final int warmupTicks;
    private final int windowTicks;
    private final int windows;
    private final boolean sprint;
    private final int workers;
    private final int isolation;

    /**
     * False writes {@code parallelSpawning = false} (vanilla serial spawn count, and vanilla's per-chunk thunder,
     * checks and attempt inline in its order) for a serial-spawning arm of an enabled run. Only meaningful with
     * {@code mixed.mode=enabled}.
     */
    private final boolean parallelSpawning;

    /** Null leaves C2ME on its own default. */
    private final @Nullable Integer c2meParallelism;
    private final int viewDistance;
    private final int simulationDistance;
    private final String heap;

    /** GC and safepoint logging into the run directory's {@code gc.log}. */
    private final boolean gcLog;

    /**
     * Ticks of JFR ({@code -Plive.jfr=true}) before the first window, so starting the recording is not measured. At
     * least one: with no lead, starting JFR would fall inside the first window's first completion gap.
     */
    private final int jfrLeadTicks;
    private final List<String> extraJvmArgs;

    MixedBenchSettings(Function<String, @Nullable String> property) {
        StrictProperties properties = new StrictProperties(property);
        this.mode = properties.choice("mixed.mode", "enabled", List.of("enabled", "serial"));
        this.players = properties.integer("mixed.players", 8, 1, 64);
        this.bases = properties.integer("mixed.bases", 4, 1, 16);
        this.warmupTicks = properties.integer("mixed.warmup", 1600, 0, 1_000_000);
        this.windowTicks = properties.integer("mixed.window", 1200, 20, 1_000_000);
        this.windows = properties.integer("mixed.windows", 5, 1, 1_000);
        this.sprint = properties.flag("mixed.sprint", false);
        this.workers = properties.integer("mixed.workers", 0, 0, 1_024);
        this.isolation = properties.integer("mixed.isolation", 2, 1, 16);
        this.parallelSpawning = properties.flag("mixed.parallelSpawning", true);
        if (!this.parallelSpawning && !this.mode.equals("enabled")) {
            throw new IllegalArgumentException(
                    "mixed.parallelSpawning=false needs mixed.mode=enabled (serial mode disables it already)");
        }

        this.c2meParallelism = properties.optionalInteger("mixed.c2me", 1, 1_024);
        this.viewDistance = properties.integer("mixed.viewDistance", 8, 3, 32);
        this.simulationDistance = properties.integer("mixed.simulationDistance", 6, 3, 32);
        this.heap = properties.heap("mixed.heap", "4g");
        this.gcLog = properties.flag("mixed.gcLog", false);
        this.jfrLeadTicks = properties.integer("mixed.jfrLead", 200, 1, 1_000_000);
        this.extraJvmArgs = properties.arguments("mixed.jvmArgs");
        for (String arg : this.extraJvmArgs) {
            this.checkJvmArg(arg);
        }
    }

    private void checkJvmArg(String arg) {
        if (arg.matches(COLLECTOR_FLAG)) {
            throw new IllegalArgumentException(
                    "mixed.jvmArgs must not select a collector ('" + arg + "'); every run uses ZGC");
        }

        // The requested gc.log must be the one that mixed.gcLog configures: no other writer of it, and logging not
        // disabled.
        boolean changesLog = arg.startsWith("-Xloggc")
                || arg.startsWith("-Xlog:") && (arg.contains("gc.log") || arg.contains("disable"));
        if (this.gcLog && changesLog) {
            throw new IllegalArgumentException(
                    "mixed.jvmArgs must not reconfigure or disable gc.log with mixed.gcLog=true ('" + arg + "')");
        }
    }

    /** Setup and readiness take minutes. */
    @Override
    public long timeoutMinutes() {
        return 15 + (this.warmupTicks + (long) this.windowTicks * this.windows) / SLOWEST_TICKS_PER_MINUTE;
    }

    @Override
    public List<String> jvmArgs() {
        List<String> args = new ArrayList<>(List.of("-Xms" + this.heap, "-Xmx" + this.heap, LiveLaunch.ZGC));
        if (this.gcLog) {
            args.add(GC_LOG);
        }
        args.addAll(this.extraJvmArgs);
        return args;
    }

    @Override
    public Map<String, String> systemProperties() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("vanadium.mixed.mode", this.mode);
        properties.put("vanadium.mixed.players", String.valueOf(this.players));
        properties.put("vanadium.mixed.bases", String.valueOf(this.bases));
        properties.put("vanadium.mixed.warmup", String.valueOf(this.warmupTicks));
        properties.put("vanadium.mixed.window", String.valueOf(this.windowTicks));
        properties.put("vanadium.mixed.windows", String.valueOf(this.windows));
        properties.put("vanadium.mixed.sprint", String.valueOf(this.sprint));
        properties.put("vanadium.mixed.parallelSpawning", String.valueOf(this.parallelSpawning));
        properties.put("vanadium.mixed.jfrLead", String.valueOf(this.jfrLeadTicks));
        return properties;
    }

    @Override
    public LiveSettings liveSettings() {
        Map<String, String> server = new LinkedHashMap<>();
        server.put("level-type", "minecraft:normal");
        server.put("difficulty", "normal");
        server.put("view-distance", String.valueOf(this.viewDistance));
        server.put("simulation-distance", String.valueOf(this.simulationDistance));
        server.put("max-players", String.valueOf(this.players));
        // A stalled tick (or setup) ends the run after five minutes with vanilla's crash report and full thread dump.
        server.put("max-tick-time", "300000");
        // The simulated clients follow terrain height; vanilla's floating check is not part of the workload.
        server.put("allow-flight", "true");

        Map<String, String> vanadium = new LinkedHashMap<>();
        vanadium.put("enabled", String.valueOf(this.mode.equals("enabled")));
        vanadium.put("workers", String.valueOf(this.workers));
        vanadium.put("isolation", String.valueOf(this.isolation));
        // Written only when set, so default runs keep the configuration that earlier results were measured with.
        if (!this.parallelSpawning) {
            vanadium.put("parallelSpawning", "false");
        }
        return new LiveSettings(server, vanadium, this.c2meParallelism);
    }

    /** Line counts are lower bounds: readiness adds ticks, and {@code jfr_start} a boundary. */
    @Override
    public Map<String, Long> expectedOutputs() {
        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("mixed-bench/windows.csv", this.windows + 1L);
        outputs.put("mixed-bench/ticks.csv", 1 + this.warmupTicks + (long) this.windowTicks * this.windows);
        outputs.put("mixed-bench/boundaries.csv", 4L + this.windows);
        outputs.put("mixed-bench/threads.csv", 2L);
        outputs.put("mixed-bench/entities.csv", 2L);
        outputs.put("vanadium/results/mixed-bench-*.json", 1L);
        if (this.gcLog) {
            outputs.put("gc.log", 1L);
        }
        return outputs;
    }
}
