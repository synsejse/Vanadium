package com.synsenetwork.vanadium.combat;

import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * One knockback, which halves the movement there is and throws the target away.
 *
 * @param power 0 or less if the target resists all of it
 * @param x     in blocks per tick, away from the target's new direction, as {@code z}
 */
public record Push(double power, double x, double z) {
    /** Vanilla throws a target in a random direction if both stand in the same place. */
    private static final double MIN_DISTANCE_SQUARED = 1.0E-5F;

    private static final double MAX_LIFT = 0.4;

    /**
     * @param x towards the attacker, of any length, as {@code z}
     * @return null if only vanilla's random numbers can say where the target goes
     */
    static @Nullable Push of(double strength, double resistance, double x, double z) {
        double power = strength * (1.0 - resistance);
        if (power <= 0.0) {
            return new Push(0.0, 0.0, 0.0);
        }
        if (x * x + z * z < MIN_DISTANCE_SQUARED) {
            return null;
        }

        Vec3 away = new Vec3(x, 0.0, z).normalize().scale(power);
        return new Push(power, away.x, away.z);
    }

    public boolean isResisted() {
        return this.power <= 0.0;
    }

    /** The target's movement after it. */
    public Vec3 apply(Vec3 movement, boolean onGround) {
        return new Vec3(movement.x / 2.0 - this.x,
                onGround ? Math.min(MAX_LIFT, movement.y / 2.0 + this.power) : movement.y,
                movement.z / 2.0 - this.z);
    }
}
