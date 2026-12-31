package com.synsenetwork.vanadium.spawning;

import org.jspecify.annotations.Nullable;

/** Duck interface on {@code LocalMobCapCalculator}. */
public interface LocalMobCapCalculatorAccess {
    /** Null if vanilla's maps hold the counts. */
    @Nullable PlayerMobCaps vanadium$caps();
}
