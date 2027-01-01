package com.synsenetwork.vanadium.tick;

/** A tick's waves, in order: those of a {@link RegionGrid} and the flat ones, whose tasks may all overlap. */
public enum Stage {
    SCHEDULED_TICK,

    /** Flat: a level's mobs, counted in slices before any spawn. */
    SPAWN_COUNTS,
    SPAWNING,
    CHUNK,

    /** Flat. */
    ENTITY,
    BLOCK_ENTITY,

    /** Flat: the sections of the chunks that a player is sent. */
    CHUNK_PACKETS,

    /** Flat: what changed about every entity. */
    TRACKING,

    /** Flat: what each player gets to see of it. */
    OUTPUT,
}
