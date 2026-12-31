package com.synsenetwork.vanadium.io;

import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import org.jspecify.annotations.Nullable;

/** Implemented by {@code SavedDataStorage}. */
public interface SavedDataStorageAccess {
    /**
     * Null when there is no such data, and while its file is being read in the background, which the first call starts.
     */
    <T extends SavedData> @Nullable T vanadium$getOrRead(SavedDataType<T> type);
}
