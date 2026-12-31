package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** {@code -Pcrowd.*} properties of the manual crowd benchmark (many real connections and mobs in one small area). */
final class CrowdBenchSettings implements FixtureSettings {
    /** Measured ticks are allowed a quarter of full speed. */
    private static final int SLOWEST_TICKS_PER_MINUTE = 300;

    /** That many more join while the stutters are measured. */
    private static final int LATE_PLAYERS = 20;

    private final int players;
    private final int mobs;
    private final int items;

    /** Half the side of the fenced square everyone stays in. */
    private final int radius;
    private final int warmupTicks;
    private final int windowTicks;
    private final int windows;
    private final int clientThreads;

    /**
     * What happens after the windows to make the server stutter, as {@code cause,cause} or {@code all}: saves, joins,
     * explosions, new terrain. The bench refuses a name it does not know, and causes that take more players out of the
     * crowd than it has.
     */
    private final String stutters;

    /** False runs the same crowd with {@code enabled = false} (structural mixins stay; not a no-mod control). */
    private final boolean enabled;
    private final int workers;
    private final int viewDistance;
    private final int simulationDistance;

    /** Vanilla's {@code network-compression-threshold}; -1 turns compression off (as behind a proxy). */
    private final int compression;
    private final String heap;

    /** More {@code vanadium.toml} entries for one arm of a comparison. */
    private final Map<String, String> options;

    /**
     * Live options that every other window changes. Both arms then share the server, the crowd and whatever else the
     * machine does, so a difference shows that two runs would drown in their own.
     */
    private final Map<String, String> compared;
    private final List<String> extraJvmArgs;

    CrowdBenchSettings(Function<String, @Nullable String> property) {
        StrictProperties properties = new StrictProperties(property);
        this.players = properties.integer("crowd.players", 60, 1, 1_000);
        this.mobs = properties.integer("crowd.mobs", 800, 0, 20_000);
        this.items = properties.integer("crowd.items", 100, 0, 10_000);
        this.radius = properties.integer("crowd.radius", 24, 4, 128);
        this.warmupTicks = properties.integer("crowd.warmup", 600, 1, 1_000_000);
        this.windowTicks = properties.integer("crowd.window", 400, 20, 1_000_000);
        this.windows = properties.integer("crowd.windows", 2, 1, 1_000);
        this.clientThreads = properties.integer("crowd.clientThreads", 2, 1, 64);
        this.stutters = properties.text("crowd.stutters", "");
        this.enabled = properties.flag("crowd.enabled", true);
        this.workers = properties.integer("crowd.workers", 0, 0, 1_024);
        this.viewDistance = properties.integer("crowd.viewDistance", 8, 3, 32);
        this.simulationDistance = properties.integer("crowd.simulationDistance", 6, 3, 32);
        this.compression = properties.integer("crowd.compression", 256, -1, 1_000_000);
        this.heap = properties.heap("crowd.heap", "2g");
        this.options = properties.assignments("crowd.options");
        this.compared = properties.assignments("crowd.compare");
        if (!this.compared.isEmpty() && this.windows % 4 != 0) {
            throw new IllegalArgumentException("crowd.windows must be a multiple of 4 with crowd.compare");
        }

        this.extraJvmArgs = properties.arguments("crowd.jvmArgs");
    }

    /** Joining takes up to two minutes. */
    @Override
    public long timeoutMinutes() {
        return 8 + (this.warmupTicks + (long) this.windowTicks * this.windows) / SLOWEST_TICKS_PER_MINUTE;
    }

    @Override
    public List<String> jvmArgs() {
        List<String> args = new ArrayList<>(List.of("-Xms" + this.heap, "-Xmx" + this.heap, LiveLaunch.ZGC));
        args.addAll(this.extraJvmArgs);
        return args;
    }

    @Override
    public Map<String, String> systemProperties() {
        List<String> compared = new ArrayList<>();
        this.compared.forEach((key, value) -> compared.add(key + "=" + value));

        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("vanadium.crowd.players", String.valueOf(this.players));
        properties.put("vanadium.crowd.mobs", String.valueOf(this.mobs));
        properties.put("vanadium.crowd.items", String.valueOf(this.items));
        properties.put("vanadium.crowd.radius", String.valueOf(this.radius));
        properties.put("vanadium.crowd.warmup", String.valueOf(this.warmupTicks));
        properties.put("vanadium.crowd.window", String.valueOf(this.windowTicks));
        properties.put("vanadium.crowd.windows", String.valueOf(this.windows));
        properties.put("vanadium.crowd.clientThreads", String.valueOf(this.clientThreads));
        properties.put("vanadium.crowd.stutters", this.stutters);
        properties.put("vanadium.crowd.compare", String.join(",", compared));
        return properties;
    }

    @Override
    public LiveSettings liveSettings() {
        Map<String, String> server = new LinkedHashMap<>();
        // Offline mode, so the bots can log in; everything after authentication is the normal protocol.
        server.put("online-mode", "false");
        server.put("white-list", "false");
        server.put("enforce-secure-profile", "false");
        server.put("difficulty", "normal");
        server.put("max-players", String.valueOf(this.players + LATE_PLAYERS));
        server.put("view-distance", String.valueOf(this.viewDistance));
        server.put("simulation-distance", String.valueOf(this.simulationDistance));
        server.put("network-compression-threshold", String.valueOf(this.compression));
        server.put("max-tick-time", "120000");
        server.put("allow-flight", "true");

        Map<String, String> vanadium = new LinkedHashMap<>();
        vanadium.put("enabled", String.valueOf(this.enabled));
        vanadium.put("workers", String.valueOf(this.workers));
        vanadium.putAll(this.options);
        return new LiveSettings(server, vanadium, null);
    }

    @Override
    public Map<String, Long> expectedOutputs() {
        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("crowd-bench/windows.csv", this.windows + 1L);
        outputs.put("crowd-bench/threads.csv", 2L);
        outputs.put("crowd-bench/packets.csv", 2L);
        outputs.put("vanadium/results/crowd-bench-*.json", 1L);
        return outputs;
    }
}
