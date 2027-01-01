package com.synsenetwork.vanadium.gradle;

import java.util.Map;

/** What v3's terrain checks launch with. They have no options of their own and no clients. */
final class TerrainSettings {
    private TerrainSettings() {
    }

    static FixtureSettings of() {
        // Vanilla's noise instead of the flat world, with the seed that every fixture has.
        ServerSettings server = new ServerSettings(Map.of("level-type", "minecraft:normal"), Map.of(), null);
        return new FixtureSettings(10, FixtureSettings.jvmArgs("2g"), server, Map.of());
    }
}
