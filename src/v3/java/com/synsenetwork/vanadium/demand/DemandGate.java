package com.synsenetwork.vanadium.demand;

/**
 * Called by every turn that has planned a source's chunks, before the server thread can see the plan. Only tests have
 * one that does something: it holds the source, and with it that turn's worker.
 */
@FunctionalInterface
public interface DemandGate {
    DemandGate OPEN = (_, _) -> {
    };

    /**
     * On the turn's worker. Isn't called for a source that ends.
     *
     * @param chunkX of the centre that the source goes to
     * @param chunkZ of the centre that the source goes to
     */
    void planned(int chunkX, int chunkZ);
}
