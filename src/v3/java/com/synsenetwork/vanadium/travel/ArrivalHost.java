package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

import java.util.Set;

/**
 * What {@link Journeys} need from the level on the other side. An interface so that tests need no level. Nothing here
 * waits for a chunk. Server thread.
 */
interface ArrivalHost {
    /** Loads what {@link #closestPortal} has to know. */
    ChunkLoad loadReach(BlockPos exit);

    /** Loads the terrain around an exit or a portal, in which somebody can arrive and a portal be built. */
    ChunkLoad loadSurroundings(BlockPos center);

    /**
     * A block of the portal that vanilla would lead to, once its {@linkplain #loadReach reach} is loaded, or null.
     *
     * @param refused blocks that are no portal, whatever the points of interest say
     */
    @Nullable BlockPos closestPortal(BlockPos exit, Set<BlockPos> refused);

    /** Whether the block is part of a portal within the border. False if its chunk isn't loaded. */
    boolean isPortal(BlockPos pos);

    /** Whether the border still is near enough to the exit for a portal to be built in its surroundings. */
    boolean isInReach(BlockPos exit);

    /** Begins to copy the surroundings of an exit, once they are loaded. */
    SiteCapture capture(BlockPos exit);

    /** Whether the place still is what the copy says, and within the border. Reads nothing beyond the copy. */
    boolean isUnchanged(PortalSite site, SiteTerrain terrain);
}
