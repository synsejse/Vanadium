package com.synsenetwork.vanadium.mob;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

/**
 * Where a body is and how it moves.
 *
 * @param position     the middle of its underside
 * @param velocity     in blocks per turn, as vanilla's delta movement is after a tick
 * @param yRot         in degrees, as the other angles
 * @param blocked      whether something stopped it sideways in its last turn
 * @param fallDistance in blocks, since it last stood
 */
record MobPose(Vec3 position, Vec3 velocity, float yRot, float xRot, float headYRot, boolean onGround, boolean blocked,
               double fallDistance) {
    /** Server thread. */
    static MobPose of(LivingEntity mob) {
        return new MobPose(mob.position(), mob.getDeltaMovement(), mob.getYRot(), mob.getXRot(), mob.getYHeadRot(),
                mob.onGround(), mob.horizontalCollision, mob.fallDistance);
    }
}
