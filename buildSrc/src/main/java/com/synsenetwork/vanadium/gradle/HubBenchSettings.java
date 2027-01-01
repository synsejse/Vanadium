package com.synsenetwork.vanadium.gradle;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code -Phub.*} properties of v3's manual hub benchmark: connected players and mobs in one small area, something
 * that stalls at intervals, and players who explore meanwhile. Its baselines on v2 and without Vanadium take the same.
 */
final class HubBenchSettings {
    /** For starting, joining, saving and stopping. */
    private static final int SETUP_MINUTES = 10;
    private static final int MAX_STALL_MILLIS = 5_000;

    /** Each flies in a direction of its own. */
    private static final int MAX_EXPLORERS = 4;

    /** Every part of the survival workload has to get something done: a furnace takes 10 s for an item. */
    private static final int MIN_SURVIVAL_SECONDS = 30;

    private HubBenchSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        // How long each stall takes, 0 for none.
        properties.integer("hub.stallMillis", 100, 0, MAX_STALL_MILLIS);
        return workload(properties);
    }

    /** Of a server without turns. A pause elsewhere would not be the one that v3 is measured with. */
    static FixtureSettings ofBaseline(StrictProperties properties) {
        if (properties.integer("hub.stallMillis", 0, 0, MAX_STALL_MILLIS) != 0) {
            throw new IllegalArgumentException("hub.stallMillis must be 0 here: only v3 has turns to hold");
        }
        return workload(properties);
    }

    private static FixtureSettings workload(StrictProperties properties) {
        // Everyone who connects, the explorers and the survival workload's visitor among them.
        int players = properties.integer("hub.players", 4, 2, 128);
        properties.integer("hub.mobs", 256, 4, 20_000);
        int warmupSeconds = properties.integer("hub.warmupSeconds", 15, 1, 300);
        int seconds = properties.integer("hub.seconds", 30, 3, 1_800);
        // From one stall to the next.
        properties.integer("hub.stallEveryMillis", 1_000, 100, 60_000);
        boolean explore = properties.flag("hub.explore", true);
        int explorers = properties.integer("hub.explorers", 1, 1, MAX_EXPLORERS);
        // Villagers, farms, furnaces, monsters, large edits, TNT, logins and an autosave around the hub.
        boolean survival = properties.flag("hub.survival", false);
        if (!explore && explorers > 1) {
            throw new IllegalArgumentException("hub.explorers needs hub.explore=true");
        }
        int outsideTheHub = (explore ? explorers : 0) + (survival ? 1 : 0);
        if (players <= outsideTheHub) {
            throw new IllegalArgumentException("hub.players must be at least " + (outsideTheHub + 1)
                    + " here, not " + players + ": " + outsideTheHub + " of them are not in the hub");
        }
        if (survival && seconds < MIN_SURVIVAL_SECONDS) {
            throw new IllegalArgumentException(
                    "hub.seconds must be at least " + MIN_SURVIVAL_SECONDS + " with hub.survival=true");
        }

        List<String> jvmArgs = FixtureSettings.jvmArgs(properties.heap("hub.heap", "3g", 1, 64));
        // Only the JVM takes it; the fixture gets the other properties.
        properties.values().remove("hub.heap");

        // Twice the measured time, for a server that falls behind.
        long timeoutMinutes = SETUP_MINUTES + Math.ceilDiv(2 * (warmupSeconds + seconds), 60);
        return new FixtureSettings(timeoutMinutes, jvmArgs, serverSettings(players), Map.of("hub.json", 1L));
    }

    private static ServerSettings serverSettings(int players) {
        Map<String, String> server = new LinkedHashMap<>();
        // Offline mode, so the clients can log in; everything after authentication is the normal protocol.
        server.put("online-mode", "false");
        server.put("white-list", "false");
        server.put("enforce-secure-profile", "false");
        server.put("max-players", String.valueOf(players));
        server.put("view-distance", "6");
        server.put("simulation-distance", "4");
        // The clients move without physics; vanilla's floating check is not part of the workload.
        server.put("allow-flight", "true");
        return new ServerSettings(server, Map.of(), null);
    }
}
