package com.synsenetwork.vanadium.spawning;

import org.jspecify.annotations.Nullable;

/** Duck interface on {@code LocalMobCapCalculator} for sharing and syncing its per-tick player snapshot. */
public interface LocalMobCapAccess {
    @Nullable SpawningPlayerSnapshot vanadium$playerSnapshot();

    void vanadium$syncSnapshotCounts();
}
