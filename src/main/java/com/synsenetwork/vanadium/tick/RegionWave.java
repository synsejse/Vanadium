package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.List;

/** One stage's execution policy; the caller joins every participant before inspecting the result. */
sealed interface RegionWave permits ClaimWave, DataflowWave {
    /** One loop per participant; each returns once it has nothing left to do. */
    List<Runnable> participants(int participants);

    /** Time participants spent running regions, excluding waiting; valid after the wave. */
    long busyNanos();

    /** The first region failure, rethrown by the caller after the wave, or null. */
    @Nullable Throwable failure();
}
