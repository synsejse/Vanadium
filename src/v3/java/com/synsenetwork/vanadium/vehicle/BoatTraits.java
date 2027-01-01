package com.synsenetwork.vanadium.vehicle;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * What doesn't change about a boat or raft while it has turns, in blocks.
 *
 * @param rideHeight        how far above its underside riders are attached
 * @param singleRiderOffset how far in front of its middle a rider sits alone
 * @param maxRiders         how many fit in, one less with a chest
 */
record BoatTraits(float width, float height, double rideHeight, float singleRiderOffset, int maxRiders) {
    /** As {@code EntityDimensions.makeBoundingBox}. */
    AABB box(Vec3 position) {
        float half = this.width / 2.0F;
        return new AABB(position.x - half, position.y, position.z - half,
                position.x + half, position.y + this.height, position.z + half);
    }
}
