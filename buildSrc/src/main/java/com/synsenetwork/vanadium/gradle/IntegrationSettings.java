package com.synsenetwork.vanadium.gradle;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code -Plive.*} properties of the integration suite. */
final class IntegrationSettings {
    private IntegrationSettings() {
    }

    static FixtureSettings of(StrictProperties properties) {
        // What the scenarios take together at most.
        properties.integer("live.ticks", 1_500, 1, 100_000);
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

    /** Of v3's suite, which has no options of its own. */
    static FixtureSettings ofV3() {
        // Two observers stay connected while a settler and a scout travel.
        ServerSettings server = new ServerSettings(
                Map.of("online-mode", "false", "white-list", "false", "max-players", "4"), Map.of(), null);
        // SaveChecks fails the writes of StalledSave, whose UUID comes from the offline login.
        byte[] name = "OfflinePlayer:StalledSave".getBytes(StandardCharsets.UTF_8);
        String player = UUID.nameUUIDFromBytes(name).toString();
        List<String> expectedErrors = List.of(player + ".dat could ", player + ".json could ",
                // LoginEntityChecks tells one login that a chunk's entities could not be read.
                "Returning can't join near chunk [-400, -401] in minecraft:overworld",
                // RespawnChecks removes the tickets of a player waiting to respawn.
                "can't respawn, because the chunks there can't be loaded",
                // EndPortalChecks removes the shared destination tickets of a traveller.
                "Endfarer can't leave through the End portal at",
                // GatewayChecks removes one exit ticket shared by a player and a pig.
                "can't leave through the End gateway at",
                // LevelFileChecks stops the write before it reaches the disk.
                "level.dat could not be written. Its content is kept in memory until the next save",
                // SaveFlushChecks puts a folder in the scoreboard's place, and fails a chunk as SaveClientsChecks does.
                "Could not save data to scoreboard.dat",
                "The flushed save could not write everything to the disk: the data of the server",
                "The flushed save could not write everything to the disk: the chunks of minecraft:overworld");
        return new FixtureSettings(10, FixtureSettings.jvmArgs("2g"), server, Map.of(), expectedErrors);
    }
}
