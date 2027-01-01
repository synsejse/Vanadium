package com.synsenetwork.vanadium.interest;

import net.minecraft.server.network.ServerPlayerConnection;

/** What decides how far one player sees at this moment. Server thread. */
public interface Sight {
    /** Whom {@link TrackedEntityAccess#vanadium$seenBy} lists. */
    ServerPlayerConnection viewer();

    double x();

    double z();

    /** The player's view distance, which no entity's range exceeds. In blocks. */
    int viewBlocks();

    /** Whether the client has this chunk, which it needs before the entities in it. */
    boolean hasChunk(int chunkX, int chunkZ);

    /** How far an entity with this range is shown on this server, in blocks. Never less for a larger range. */
    int scaled(int range);
}
