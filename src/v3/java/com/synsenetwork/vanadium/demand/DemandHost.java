package com.synsenetwork.vanadium.demand;

/**
 * What {@link PlayerDemand} changes and asks in a level, by packed chunk position. An interface so that tests need no
 * level. Server thread.
 */
interface DemandHost {
    /** Lets the chunk load for the players near it. It has no such ticket yet. */
    void addTicket(long chunk);

    /** Takes back that ticket, and no other. */
    void removeTicket(long chunk);

    /** Whether a chunk with such a ticket is still on its way. False also if loading has failed. */
    boolean isLoading(long chunk);
}
