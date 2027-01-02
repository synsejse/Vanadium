package com.synsenetwork.vanadium.hubbench;

import org.jspecify.annotations.Nullable;

/** Where a level counts its {@link EntityVisits}, which only {@link TurnObserver} sets. Server thread. */
public interface EntityVisitsAccess {
    /** Null outside the measured time, and in a run that doesn't count them. */
    @Nullable EntityVisits vanadium$entityVisits();

    /** Between two ticks of the server, so that no visit is seen only in part. */
    void vanadium$setEntityVisits(@Nullable EntityVisits visits);
}
