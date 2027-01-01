package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.io.MapFiles;
import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.SavedDataStorage;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Who carries a map does without it until its file is read in the background. Everybody gets the same map then. */
final class MapFileChecks {
    private static final long READING_SECONDS = 10;
    private static final Field CACHE = Reflection.field(SavedDataStorage.class, "cache");

    private final ServerLevel level;

    MapFileChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        SavedDataStorage storage = this.level.getServer().getDataStorage();
        MapId id = this.level.getFreeMapId();
        this.level.setMapData(id,
                MapItemSavedData.createFresh(4000, 4000, (byte) 2, false, false, this.level.dimension()));
        storage.saveAndJoin();
        // As after a restart.
        Reflection.<Map<?, ?>>get(CACHE, storage).remove(MapItemSavedData.type(id));
        check(MapFiles.getOrRead(id, this.level) == null, "the server waited for the file");
        this.awaitFile(id);

        MapItemSavedData read = MapFiles.getOrRead(id, this.level);
        check(read != null, "the map is gone again");
        check(read.scale == 2 && this.level.getMapData(id) == read,
                id + " is another map for whoever needs it at once");
        check(MapFiles.getOrRead(new MapId(1_000_000), this.level) == null, "there is a map that nobody made");
        System.out.println("MAP_FILE_CHECKS_PASSED");
    }

    private void awaitFile(MapId id) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READING_SECONDS);
        try {
            while (MapFiles.getOrRead(id, this.level) == null) {
                check(System.nanoTime() < deadline, "the map was never read");
                Thread.sleep(1);
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
