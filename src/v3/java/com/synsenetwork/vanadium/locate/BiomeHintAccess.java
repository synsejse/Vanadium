package com.synsenetwork.vanadium.locate;

import org.jspecify.annotations.Nullable;

/**
 * The entry that Minecraft's lookup of a biome by its climate has found last on this thread. It is no mere shortcut:
 * where two biomes fit a climate equally well, the lookup stays with the last one. Any thread, each for itself.
 */
public interface BiomeHintAccess {
    /** Null before the thread's first lookup. */
    @Nullable Object vanadium$biomeHint();

    /** @param hint from the same object, on any thread */
    void vanadium$setBiomeHint(@Nullable Object hint);
}
