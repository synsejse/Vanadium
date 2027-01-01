package com.synsenetwork.vanadium.spawning;

/**
 * Called by every scout that has searched its area, before the host can see the result. Only tests have one that does
 * something: it holds the area, and with it that turn's worker.
 */
@FunctionalInterface
public interface ScoutGate {
    ScoutGate OPEN = (_, _, _) -> {
    };

    /**
     * On the turn's worker.
     *
     * @param areaX    the chunk coordinate divided by 8, as {@code areaZ}
     * @param clusters for how many starts there are sites
     */
    void scouted(int areaX, int areaZ, int clusters);
}
