package com.synsenetwork.vanadium.fluid;

import org.jspecify.annotations.Nullable;

/** Connects vanilla's {@code LevelTicks} of a level's fluids with its {@link FluidTurns}. Server thread. */
public interface FluidTicksAccess {
    /** What has the ticks that were taken from this queue and aren't done, or null if nothing has. */
    @Nullable FluidTurns vanadium$flows();

    void vanadium$setFlows(@Nullable FluidTurns flows);
}
