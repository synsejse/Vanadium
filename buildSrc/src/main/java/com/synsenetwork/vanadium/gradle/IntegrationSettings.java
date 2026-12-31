package com.synsenetwork.vanadium.gradle;

import java.util.List;
import java.util.Map;

/** {@code -Plive.*} properties of the integration suite. */
final class IntegrationSettings {
    private IntegrationSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        // What the scenarios take together at most.
        properties.integer("live.ticks", 1_500, 1, 1_000_000);
        // False keeps the ticks at normal speed, for debugging.
        properties.flag("live.sprint", true);

        // Lets the clients of the login checks in.
        ServerSettings server =
                ServerSettings.small(Map.of("online-mode", "false", "white-list", "false", "max-players", "5"));
        // The journey checks have a portal that leads nowhere and a player without a place to respawn.
        List<String> expectedErrors = List.of("cannot leave through the portal at",
                "Failed to handle packet net.minecraft.network.protocol.game.ServerboundClientCommandPacket");
        return new FixtureSettings(5, FixtureSettings.jvmArgs("2g"), server, Map.of(), expectedErrors);
    }
}
