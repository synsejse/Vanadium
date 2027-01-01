package com.synsenetwork.vanadium.projectile;

import org.jspecify.annotations.Nullable;

/** What {@link ArrowTurns} needs of a vanilla arrow. Server thread. */
public interface ArrowAccess {
    boolean vanadium$isInGround();

    /** The step whose path the arrow's next tick takes in place of its own search, or null for none. */
    void vanadium$setStep(@Nullable FlightStep step);
}
