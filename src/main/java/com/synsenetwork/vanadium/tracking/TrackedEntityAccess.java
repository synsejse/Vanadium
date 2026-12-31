package com.synsenetwork.vanadium.tracking;

/** Implemented by {@code ChunkMap.TrackedEntity}. */
public interface TrackedEntityAccess {
    TrackedState vanadium$trackedState();
}
