package com.synsenetwork.vanadium.generation;

import org.jspecify.annotations.Nullable;

/** The blocks of one section, which {@link TerrainWrites} can own. */
public interface TerrainStatesAccess {
    /**
     * Any thread. One that doesn't own the section may see an old value, but never one of its own: only the owner sets
     * itself, and it takes itself out before it goes on.
     */
    @Nullable TerrainWrites vanadium$terrainWrites();

    /** Only by the thread that has Minecraft's detector of this section. */
    void vanadium$setTerrainWrites(@Nullable TerrainWrites writes);
}
