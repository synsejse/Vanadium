package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * Where a journey begins, and what vanilla would look for at that moment.
 *
 * @param corner   the lowest corner of the portal's opening that the traveller stands in, which tells portals apart
 * @param axis     the one that opening stretches along, and a new portal on the other side as well
 * @param exit     the traveller's place on the other side, in block coordinates there and within its border
 * @param mayBuild whether a portal may be built there. Not for spectators
 */
record Departure(BlockPos corner, Direction.Axis axis, BlockPos exit, boolean mayBuild) {
}
