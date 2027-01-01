package com.synsenetwork.vanadium.furnace;

/**
 * Called by every turn that has worked out a furnace's next state and not claimed anything yet. Only tests have one
 * that does something: it holds the turn of the furnace that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface FurnaceGate {
    FurnaceGate OPEN = _ -> {
    };

    /**
     * On the turn's worker. Once per attempt.
     *
     * @param position packed block position
     */
    void planned(long position);
}
