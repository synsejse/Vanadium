package com.synsenetwork.vanadium.tick;

/** A tick's waves, in order: those of a {@link RegionGrid} and the flat ones, whose tasks may all overlap. */
public enum Stage {
    SCHEDULED_TICK,
    SPAWNING,
    CHUNK,

    /** Flat. */
    ENTITY,
    BLOCK_ENTITY,

    /** Flat: what changed about every entity. */
    TRACKING,

    /** Flat: what each player gets to see of it. */
    OUTPUT,
}
