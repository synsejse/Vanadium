package com.synsenetwork.vanadium.combat;

import net.minecraft.world.phys.Vec3;

/**
 * One click on a target, as both were when it arrived. Immutable.
 *
 * @param charge   vanilla's attack strength, from 0 to 1. The click has used it up
 * @param falling  whether a charged hit is critical
 * @param maySweep whether a charged hit that is neither critical nor a sprinting one hits others, too
 * @param yRot     the attacker's, in degrees
 * @param from     the attacker's position
 * @param at       the target's position
 * @param tick     the target's {@code tickCount}
 */
record Swing(float charge, boolean sprinting, boolean falling, boolean maySweep, float yRot, Vec3 from, Vec3 at,
             int tick) {
}
