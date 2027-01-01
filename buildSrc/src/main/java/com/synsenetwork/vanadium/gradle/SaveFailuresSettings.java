package com.synsenetwork.vanadium.gradle;

import java.util.List;
import java.util.Map;

/** What v3's checks of failing saves launch with. They have no options of their own and no clients. */
final class SaveFailuresSettings {
    private SaveFailuresSettings() {
    }

    static FixtureSettings of() {
        List<String> expectedErrors = List.of(
                // PoiSaveChecks: points of interest and an entity that can't be copied.
                "The points of interest of chunk [-150, 400] in ",
                "The entities of chunk [-150, 430] could not be copied. They stay in memory",
                "The entities of chunk [-150, 430] could not be copied for the entities of minecraft:overworld",
                "Not everything could be saved: the points of interest of minecraft:overworld",
                "Not everything could be saved: the entities of minecraft:overworld",
                // UncopiedChunkChecks: a chunk that can't be copied or encoded, and is lost when the server stops.
                "Failed to save chunk -150,300",
                "Chunk [-150, 300] of minecraft:overworld could not be saved before it was unloaded",
                "Not everything could be saved: the chunks of minecraft:overworld",
                // UncopiedChunkChecks: a damaged file of entities. The last one is of the level that closes.
                "Failed to load entity chunk [900, 900]",
                "Failed to load chunk 900,900",
                "Failed to read chunk [900, 900]",
                "The entities in chunk [900, 900] were not saved for the entities of minecraft:overworld",
                "The entities in chunk [900, 900] were not saved, because those in its file can't be read",
                // Both: the flushed saves, and the end of the server.
                "The flushed save could not write everything to the disk: the chunks of minecraft:overworld",
                "The flushed save could not write everything to the disk: the entities of minecraft:overworld",
                "The server stops, and not everything could be saved",
                "Not everything could be saved: what minecraft:overworld had left when it closed");
        ServerSettings server = new ServerSettings(Map.of(), Map.of(), null);
        return new FixtureSettings(5, FixtureSettings.jvmArgs("2g"), server, Map.of(), expectedErrors);
    }
}
