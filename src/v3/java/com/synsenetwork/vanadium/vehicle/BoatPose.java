package com.synsenetwork.vanadium.vehicle;

import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

/**
 * Where a boat is and how it moves.
 *
 * @param position          the middle of its underside
 * @param velocity          in blocks per turn, as vanilla's delta movement is after a tick
 * @param yRot              in degrees, as {@code xRot}
 * @param blocked           whether something stopped it sideways in its last turn
 * @param fallDistance      in blocks, since it last stood or swam
 * @param status            what carried it at the start of its last turn
 * @param lastVerticalSpeed its speed upwards before its last collision, by which vanilla looks for the surface
 */
record BoatPose(Vec3 position, Vec3 velocity, float yRot, float xRot, boolean onGround, boolean blocked,
                double fallDistance, AbstractBoat.Status status, double lastVerticalSpeed) {
}
