package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.phys.Vec3;

/**
 * Where the server thread has a player, and so where the turns go on from. Each one is another object, also with the
 * same values: whatever was worked out from an earlier one is worked out again.
 *
 * @param life       changes with the player object and the level, and never comes back in a session
 * @param after      the sequence of the last move that the position includes
 * @param position   in block coordinates
 * @param dimensions of the player in their pose
 * @param stepHeight the most that the player steps up, in blocks
 * @param terrain    of the level, to be read by the session's turns only
 */
record MoveBase(long life, long after, Vec3 position, EntityDimensions dimensions, float stepHeight,
                TerrainView terrain) {
}
