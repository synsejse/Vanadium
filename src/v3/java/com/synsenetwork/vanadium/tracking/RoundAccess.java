package com.synsenetwork.vanadium.tracking;

/**
 * What {@link TrackingRounds} asks of vanilla's {@code ChunkMap.TrackedEntity}, and that of its {@code ServerEntity}.
 * Server thread.
 */
public interface RoundAccess {
    /**
     * Takes note of a tick in which vanilla would send nothing about the entity. False if it might send something, or
     * if the entity has no turns: then vanilla's own visit has to follow, which takes note of the tick itself.
     */
    boolean vanadium$passUnchanged();
}
