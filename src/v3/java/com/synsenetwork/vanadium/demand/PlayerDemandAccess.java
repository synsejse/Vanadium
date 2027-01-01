package com.synsenetwork.vanadium.demand;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.TicketStorage;
import org.jspecify.annotations.Nullable;

/** What {@link PlayerDemand} needs of a level's vanilla distance manager. Server thread. */
public interface PlayerDemandAccess {
    /** Null before the level's simulation starts. Stays once closed, because vanilla has not counted the players. */
    @Nullable PlayerDemand vanadium$demand();

    void vanadium$setDemand(PlayerDemand demand);

    /** The server's view distance, in chunks. */
    int vanadium$viewDistance();

    TicketStorage vanadium$ticketStorage();

    /** By packed position, or null if nothing loads the chunk. */
    @Nullable ChunkHolder vanadium$chunk(long chunk);
}
