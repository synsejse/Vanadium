package com.synsenetwork.vanadium.mob;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Whom a hostile mob hunts, as the server thread saw them last. It can be out of date: turns go where this says, and
 * only {@link HostileMobs} hits anybody, after a look at the live entity.
 *
 * @param entity   the network ID, which no later life of a player has again
 * @param position the middle of the underside
 * @param width    in blocks, as the height and the eyes' height
 * @param visible  whether the mob saw them in that look. Only told to those who shoot
 */
record Prey(int entity, Vec3 position, float width, float height, float eyeHeight, boolean visible) {
    /** Of somebody whom the mob sees. */
    Prey(int entity, Vec3 position, float width, float height, float eyeHeight) {
        this(entity, position, width, height, eyeHeight, true);
    }

    /** Server thread. */
    static Prey of(LivingEntity entity) {
        return new Prey(entity.getId(), entity.position(), entity.getBbWidth(), entity.getBbHeight(),
                entity.getEyeHeight());
    }

    /** The same place, where the mob doesn't see them any more. */
    Prey hidden() {
        return this.visible
                ? new Prey(this.entity, this.position, this.width, this.height, this.eyeHeight, false) : this;
    }

    Vec3 eyes() {
        return this.position.add(0.0, this.eyeHeight, 0.0);
    }

    /** Whether it touches the box after that has grown by so many blocks sideways, as vanilla's melee range does. */
    boolean isWithin(AABB box, double reach) {
        double half = this.width / 2.0;
        return this.position.x + half > box.minX - reach && this.position.x - half < box.maxX + reach
                && this.position.z + half > box.minZ - reach && this.position.z - half < box.maxZ + reach
                && this.position.y + this.height > box.minY && this.position.y < box.maxY;
    }

    /** Whether the other sight says the same but for a move of so many blocks. */
    boolean isNear(Prey other, double distance) {
        return this.entity == other.entity && this.width == other.width && this.height == other.height
                && this.eyeHeight == other.eyeHeight && this.visible == other.visible
                && this.position.distanceToSqr(other.position) <= distance * distance;
    }
}
