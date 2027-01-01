package com.synsenetwork.vanadium.action;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * What a worker knows of a player who breaks a block at once, as it was when the input arrived. Immutable.
 *
 * @param pos     immutable
 * @param stateId vanilla's id of the block state that was there
 * @param eye     the player's, in block coordinates
 * @param range   in blocks from the eye to the nearest point of the block
 */
record BreakInput(TerrainSource terrain, BlockPos pos, int stateId, Vec3 eye, double range) {
}
