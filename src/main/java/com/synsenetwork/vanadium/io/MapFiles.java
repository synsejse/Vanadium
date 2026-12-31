package com.synsenetwork.vanadium.io;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.jspecify.annotations.Nullable;

/** Maps for those who look at one every few ticks, carried or framed, and can do without it until its file is read. */
public final class MapFiles {
    private MapFiles() {
    }

    public static @Nullable MapItemSavedData getOrRead(@Nullable MapId id, ServerLevel level) {
        if (id == null) {
            return null;
        }

        SavedDataStorageAccess data = (SavedDataStorageAccess) level.getServer().getDataStorage();
        return data.vanadium$getOrRead(MapItemSavedData.type(id));
    }
}
