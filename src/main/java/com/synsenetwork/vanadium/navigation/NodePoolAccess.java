package com.synsenetwork.vanadium.navigation;

import net.minecraft.world.level.pathfinder.NodeEvaluator;
import org.jspecify.annotations.Nullable;

/**
 * A search in which a {@link NodeEvaluator} takes its nodes from a {@link WalkScratch}.
 */
public interface NodePoolAccess {
    void vanadium$beginNodePool();

    void vanadium$endNodePool();

    /** Null outside such a search. */
    @Nullable WalkScratch vanadium$nodeScratch();
}
