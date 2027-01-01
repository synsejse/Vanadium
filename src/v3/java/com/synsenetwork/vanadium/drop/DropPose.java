package com.synsenetwork.vanadium.drop;

import net.minecraft.world.phys.Vec3;

/**
 * Where an item is and how it moves.
 *
 * @param position     the middle of its underside
 * @param velocity     in blocks per turn, as vanilla's delta movement is after a tick
 * @param blocked      whether something stopped it sideways when it last moved
 * @param fallDistance in blocks, since it last stood
 */
record DropPose(Vec3 position, Vec3 velocity, boolean onGround, boolean blocked, double fallDistance) {
}
