package com.synsenetwork.vanadium.decoration;

import org.jspecify.annotations.Nullable;

/**
 * A chunk between its terrain and its features. Written by the generation step that has the chunk, and read by the
 * next one, which also keeps the ores of a later decoration step here until it gets to them. Vanilla's future of the
 * status orders the two.
 */
public interface OreLayerAccess {
    /** Null before the terrain is done, after the ores are placed, and in a chunk that was loaded in between. */
    @Nullable OreLayer vanadium$oreLayer();

    void vanadium$setOreLayer(@Nullable OreLayer layer);
}
