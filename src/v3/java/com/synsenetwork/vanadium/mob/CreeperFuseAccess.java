package com.synsenetwork.vanadium.mob;

/** The fuse of a vanilla creeper, which vanilla keeps to itself. Server thread. */
public interface CreeperFuseAccess {
    /** Whether the fuse is out, or burns back after it was lit, and the next tick of it can't end in an explosion. */
    boolean vanadium$isFuseOut();

    /** What {@code Creeper.tick} does to a fuse that {@link #vanadium$isFuseOut}: what has burnt comes back. */
    void vanadium$coolFuse();
}
