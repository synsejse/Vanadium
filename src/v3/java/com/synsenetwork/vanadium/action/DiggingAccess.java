package com.synsenetwork.vanadium.action;

import net.minecraft.core.BlockPos;

/** How far a player is with the block that they dig at, which their game mode keeps. Server thread. */
public interface DiggingAccess {
    /** Whether the block breaks if the client says now that it is done. Its chunk has to be loaded. */
    boolean vanadium$canFinish(BlockPos pos);
}
