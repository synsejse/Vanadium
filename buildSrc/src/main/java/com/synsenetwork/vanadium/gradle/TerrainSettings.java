package com.synsenetwork.vanadium.gradle;

import java.util.List;
import java.util.Map;

/** {@code -Pterrain.*} properties of v3's terrain checks, which have no clients. */
final class TerrainSettings {
    /** The blocks of 8 chunks after each of 3 steps, in 384 layers. */
    private static final long CAPTURED_LAYERS = 8 * 3 * 384;

    private TerrainSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        // The usual checks, or only those that generate chunks in one of two orders for CompareTerrainOrder.
        String order = properties.choice("terrain.order", "off", List.of("off", "forward", "reversed"));
        Map<String, Long> outputs =
                order.equals("off") ? Map.of() : Map.of(TerrainOrderCapture.FILE, CAPTURED_LAYERS);

        // Vanilla's noise instead of the flat world, with the seed that every fixture has.
        ServerSettings server = new ServerSettings(Map.of("level-type", "minecraft:normal"), Map.of(), null);
        return new FixtureSettings(10, FixtureSettings.jvmArgs("2g"), server, outputs);
    }
}
