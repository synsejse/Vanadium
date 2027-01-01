package com.synsenetwork.vanadium.save;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.function.Consumer;

/**
 * Stops a level's server when too many changes could not be saved and are kept in memory. Nothing is dropped for it,
 * and the stop tries all of them once more. {@link KeptChunks} has the same limit for chunks that can't be copied.
 */
public final class SaveLimits {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private SaveLimits() {
    }

    /** Once, when the level has its storages. Server thread. */
    public static void watch(ServerLevel level) {
        MinecraftServer server = level.getServer();
        String name = level.dimension().identifier().toString();
        Consumer<String> stop = reason -> stopServer(server, name, reason);

        PointSavesAccess points = (PointSavesAccess) level.getPoiManager();
        EntitySavesAccess entities = ((LevelEntitiesAccess) level).vanadium$entitySaves();
        ((SaveLimitAccess) points).vanadium$onTooManyKept(stop);
        ((SaveLimitAccess) entities).vanadium$onTooManyKept(stop);

        watchFiles(level.getChunkSource().chunkMap, stop);
        watchFiles(points.vanadium$files(), stop);
        watchFiles(entities.vanadium$files(), stop);
    }

    private static void watchFiles(SimpleRegionStorage storage, Consumer<String> stop) {
        // The scanner is the storage's IOWorker.
        ((SaveLimitAccess) storage.chunkScanner()).vanadium$onTooManyKept(stop);
    }

    /** As the command does: the tick that runs is the last one. Any thread. */
    private static void stopServer(MinecraftServer server, String level, String reason) {
        if (server.isRunning()) {
            server.halt(false);
            LOGGER.error("The server stops, because {} in {}. They are kept in memory and tried once more. Other "
                    + "messages have the reasons", reason, level);
        }
    }
}
