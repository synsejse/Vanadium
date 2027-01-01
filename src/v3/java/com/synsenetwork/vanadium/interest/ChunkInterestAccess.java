package com.synsenetwork.vanadium.interest;

import net.minecraft.server.level.ServerPlayer;

/** What {@link ChunkInterest} and vanilla's {@code ChunkMap} ask of each other. Server thread. */
public interface ChunkInterestAccess {
    ChunkInterest vanadium$interest();

    /** How far the player sees on this server, in chunks. */
    int vanadium$viewDistance(ServerPlayer player);
}
