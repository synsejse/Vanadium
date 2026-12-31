package com.synsenetwork.vanadium.tick;

import java.util.List;

/** One stage's execution policy; the caller joins every participant before reading the times. */
sealed interface RegionWave permits ClaimWave, DataflowWave {
    /**
     * One loop per participant. Each returns once it has nothing left to do; if a region failed, at least the
     * participant that ran it throws the failure then.
     */
    List<Runnable> participants(int participants);

    /** Time participants spent running regions, excluding waiting; valid after the wave. */
    long busyNanos();
}
