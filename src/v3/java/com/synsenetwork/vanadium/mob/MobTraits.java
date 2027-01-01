package com.synsenetwork.vanadium.mob;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * What a body's motion needs to know of its mob and doesn't change while it has turns: a mob whose attributes or size
 * change goes back to vanilla first.
 *
 * @param width             in blocks, as the height and the eyes' height
 * @param movementSpeed     vanilla's attribute, as the modifiers are
 * @param strollSpeed       the same where it only strolls
 * @param gravity           in blocks per turn, each turn
 * @param stepHeight        in blocks
 * @param jumpPower         upwards, in blocks per turn
 * @param frictionModifier  how much of the ground's friction counts
 * @param airDragModifier   how much of the air's drag counts
 * @param descent           how much of its downward velocity a turn in the air leaves, after gravity and drag
 * @param pasture           what it eats when it chooses to, or null if it doesn't eat by itself
 */
record MobTraits(float width, float height, float eyeHeight, float movementSpeed, float strollSpeed, double gravity,
                 float stepHeight, float jumpPower, float frictionModifier, float airDragModifier, double descent,
                 @Nullable Pasture pasture) {
    /** How vanilla's {@code Chicken.aiStep} slows a fall. */
    private static final double CHICKEN_DESCENT = 0.6;

    /** Of its speed, in vanilla's goal. All others stroll as fast as they hunt. */
    private static final double CREEPER_STROLL = 0.8;

    /** Of a mob that strolls and falls as most do and doesn't eat by itself. */
    MobTraits(float width, float height, float eyeHeight, float movementSpeed, double gravity, float stepHeight,
              float jumpPower, float frictionModifier, float airDragModifier) {
        this(width, height, eyeHeight, movementSpeed, movementSpeed, gravity, stepHeight, jumpPower, frictionModifier,
                airDragModifier, 1.0, null);
    }

    /** Server thread. */
    static MobTraits of(LivingEntity mob) {
        double speed = mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
        return new MobTraits(mob.getBbWidth(), mob.getBbHeight(), mob.getEyeHeight(), (float) speed,
                (float) (mob instanceof Creeper ? speed * CREEPER_STROLL : speed), mob.getGravity(), mob.maxUpStep(),
                (float) mob.getAttributeValue(Attributes.JUMP_STRENGTH),
                (float) mob.getAttributeValue(Attributes.FRICTION_MODIFIER),
                (float) mob.getAttributeValue(Attributes.AIR_DRAG_MODIFIER),
                mob instanceof Chicken ? CHICKEN_DESCENT : 1.0, null);
    }

    MobTraits withPasture(Pasture pasture) {
        return new MobTraits(this.width, this.height, this.eyeHeight, this.movementSpeed, this.strollSpeed,
                this.gravity, this.stepHeight, this.jumpPower, this.frictionModifier, this.airDragModifier,
                this.descent, pasture);
    }

    /** The box of a body that stands at the position, as vanilla's {@code EntityDimensions} make it. */
    AABB box(Vec3 position) {
        float half = this.width / 2.0F;
        return new AABB(position.x - half, position.y, position.z - half,
                position.x + half, position.y + this.height, position.z + half);
    }
}
