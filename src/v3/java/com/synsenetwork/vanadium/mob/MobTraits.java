package com.synsenetwork.vanadium.mob;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * What a body's motion needs to know of its mob and doesn't change while it has turns: a mob whose attributes or size
 * change goes back to vanilla first.
 *
 * @param width             in blocks, as the height and the eyes' height
 * @param movementSpeed     vanilla's attribute, as the modifiers are
 * @param gravity           in blocks per turn, each turn
 * @param stepHeight        in blocks
 * @param jumpPower         upwards, in blocks per turn
 * @param frictionModifier  how much of the ground's friction counts
 * @param airDragModifier   how much of the air's drag counts
 */
record MobTraits(float width, float height, float eyeHeight, float movementSpeed, double gravity, float stepHeight,
                 float jumpPower, float frictionModifier, float airDragModifier) {
    /** Server thread. */
    static MobTraits of(LivingEntity mob) {
        return new MobTraits(mob.getBbWidth(), mob.getBbHeight(), mob.getEyeHeight(),
                (float) mob.getAttributeValue(Attributes.MOVEMENT_SPEED), mob.getGravity(), mob.maxUpStep(),
                (float) mob.getAttributeValue(Attributes.JUMP_STRENGTH),
                (float) mob.getAttributeValue(Attributes.FRICTION_MODIFIER),
                (float) mob.getAttributeValue(Attributes.AIR_DRAG_MODIFIER));
    }

    /** The box of a body that stands at the position, as vanilla's {@code EntityDimensions} make it. */
    AABB box(Vec3 position) {
        float half = this.width / 2.0F;
        return new AABB(position.x - half, position.y, position.z - half,
                position.x + half, position.y + this.height, position.z + half);
    }
}
