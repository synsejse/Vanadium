package com.synsenetwork.vanadium.locate;

import net.minecraft.core.BlockPos;

/**
 * Called at the beginning of every turn of a search for a biome. Only tests have a gate that does something: it holds
 * the search, and with it that turn's worker.
 */
@FunctionalInterface
public interface LocateGate {
    LocateGate OPEN = _ -> {
    };

    /**
     * On the turn's worker.
     *
     * @param origin where the search began
     */
    void beginTurn(BlockPos origin);
}
