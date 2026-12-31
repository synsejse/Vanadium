package com.synsenetwork.vanadium.gradle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** {@code -Pcrowd.*} properties of the manual crowd benchmark (many real connections and mobs in one small area). */
final class CrowdBenchSettings {
    /** Measured ticks are allowed a quarter of full speed. */
    private static final int SLOWEST_TICKS_PER_MINUTE = 300;

    /** That many more join while the stutters are measured. */
    private static final int LATE_PLAYERS = 20;

    private CrowdBenchSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        int players = properties.integer("crowd.players", 60, 1, 1_000);
        properties.integer("crowd.mobs", 800, 0, 20_000);
        properties.integer("crowd.items", 100, 0, 10_000);
        // Half the side of the fenced square everyone stays in.
        properties.integer("crowd.radius", 24, 4, 128);
        properties.integer("crowd.clientThreads", 2, 1, 64);
        int warmupTicks = properties.integer("crowd.warmup", 600, 1, 1_000_000);
        int windowTicks = properties.integer("crowd.window", 400, 20, 1_000_000);
        int windows = properties.integer("crowd.windows", 2, 1, 1_000);
        // What happens after the windows to make the server stutter, as cause,cause or all: saves, joins, explosions,
        // new terrain. The bench refuses a name it does not know, and causes that take more players out of the crowd
        // than it has.
        properties.text("crowd.stutters", "");
        // Live options that every other window changes. Both arms then share the server, the crowd and whatever else
        // the machine does, so a difference shows that two runs would drown in their own.
        if (!properties.assignments("crowd.compare").isEmpty() && windows % 4 != 0) {
            throw new IllegalArgumentException("crowd.windows must be a multiple of 4 with crowd.compare");
        }

        List<String> jvmArgs = new ArrayList<>(FixtureSettings.jvmArgs(properties.heap("crowd.heap", "2g")));
        jvmArgs.addAll(properties.jvmArgs("crowd.jvmArgs"));

        Map<String, Long> outputs = new LinkedHashMap<>();
        outputs.put("crowd-bench/windows.csv", 1L + windows);
        outputs.put("crowd-bench/threads.csv", 2L);
        outputs.put("crowd-bench/packets.csv", 2L);
        outputs.put("vanadium/results/crowd-bench-*.json", 1L);

        // Joining takes up to two minutes.
        long timeoutMinutes = 8 + (warmupTicks + (long) windowTicks * windows) / SLOWEST_TICKS_PER_MINUTE;
        return new FixtureSettings(timeoutMinutes, jvmArgs, serverSettings(properties, players), outputs);
    }

    private static ServerSettings serverSettings(StrictProperties properties, int players) {
        Map<String, String> server = new LinkedHashMap<>();
        // Offline mode, so the bots can log in; everything after authentication is the normal protocol.
        server.put("online-mode", "false");
        server.put("white-list", "false");
        server.put("enforce-secure-profile", "false");
        server.put("difficulty", "normal");
        server.put("max-players", String.valueOf(players + LATE_PLAYERS));
        server.put("view-distance", String.valueOf(properties.integer("crowd.viewDistance", 8, 3, 32)));
        server.put("simulation-distance", String.valueOf(properties.integer("crowd.simulationDistance", 6, 3, 32)));
        // -1 turns compression off (as behind a proxy).
        server.put("network-compression-threshold",
                String.valueOf(properties.integer("crowd.compression", 256, -1, 1_000_000)));
        server.put("max-tick-time", "120000");
        server.put("allow-flight", "true");

        Map<String, String> vanadium = new LinkedHashMap<>();
        // False runs the same crowd with structural mixins alone; not a no-mod control.
        vanadium.put("enabled", String.valueOf(properties.flag("crowd.enabled", true)));
        vanadium.put("workers", String.valueOf(properties.integer("crowd.workers", 0, 0, 1_024)));
        vanadium.putAll(properties.assignments("crowd.options"));
        return new ServerSettings(server, vanadium, null);
    }
}
