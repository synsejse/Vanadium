package com.synsenetwork.vanadium.world;

import org.jspecify.annotations.Nullable;

/** A server level's {@link WorldSimulation}, which only {@link WorldSimulations} sets. Server thread. */
public interface WorldSimulationAccess {
    /** Null before the simulation starts and after it has closed. */
    @Nullable WorldSimulation vanadium$simulation();

    void vanadium$setSimulation(@Nullable WorldSimulation simulation);
}
