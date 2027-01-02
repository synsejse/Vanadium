package com.synsenetwork.vanadium.gradle;

import java.util.Map;

/** What v3 and both of the unmodified servers of the round trip launch with. It has no options of its own. */
final class RoundTripSettings {
    private RoundTripSettings() {
    }

    static FixtureSettings of() {
        // An ordinary world. One player logs in on each server.
        ServerSettings server = new ServerSettings(Map.of("level-type", "minecraft:normal", "online-mode", "false",
                "white-list", "false"), Map.of(), null);
        return new FixtureSettings(10, FixtureSettings.jvmArgs("2g"), server, Map.of());
    }
}
