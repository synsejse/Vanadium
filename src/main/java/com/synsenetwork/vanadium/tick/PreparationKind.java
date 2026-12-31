package com.synsenetwork.vanadium.tick;

/** Independent jobs run through {@link TickScheduler#prepare}, named for profiles and JFR events. */
public enum PreparationKind {
    /** Natural spawn counts over entity slices. */
    SPAWN_COUNTS,

    /** Chunk section serialization for a player's chunk batch. */
    CHUNK_PACKETS,
}
