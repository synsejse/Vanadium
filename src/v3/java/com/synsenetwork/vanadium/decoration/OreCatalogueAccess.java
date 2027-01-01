package com.synsenetwork.vanadium.decoration;

import net.minecraft.world.level.WorldGenLevel;

/** A chunk generator, which remembers its ores. Vanilla makes one for each level, but a mod's levels may share it. */
public interface OreCatalogueAccess {
    /**
     * On the thread that decorates the level's chunks, or once that has asked for it. If levels share the generator,
     * it doesn't matter which one asks.
     */
    OreCatalogue vanadium$oreCatalogue(WorldGenLevel level);
}
