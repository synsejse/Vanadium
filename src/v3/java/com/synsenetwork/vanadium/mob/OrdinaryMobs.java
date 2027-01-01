package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.scores.Team;
import org.jspecify.annotations.Nullable;

/**
 * Which mobs can have turns of their own, and when: grown pigs, cows, sheep and chickens without equipment on dry
 * ground, as long as they have nothing to do but stroll, look around, graze and lay eggs. Everything else about them,
 * such as panic, breeding, riding, leashes, effects, teams that don't push everybody and dying, is vanilla's. Server
 * thread.
 */
final class OrdinaryMobs {
    /** How far from the world border, in blocks. Its turns keep within {@link HostInput#RANGE} of a place near it. */
    private static final double BORDER_DISTANCE = 2.0 * HostInput.RANGE;

    /** How far away something solid, such as a boat, stops a mob from having its own turns, in blocks. */
    private static final double COLLIDER_DISTANCE = 1.0;

    private OrdinaryMobs() {
    }

    /** The entity if it is of a type that can have turns, else null. A mod's subclass may do something else. */
    static @Nullable Animal ofPortedType(Entity entity) {
        Class<?> type = entity.getClass();
        boolean ported = type == Pig.class || type == Cow.class || type == Sheep.class || type == Chicken.class;
        return ported ? (Animal) entity : null;
    }

    /** Whether the mob is in a state that its turns know. Asked in every tick. */
    static boolean isSuitable(ServerLevel level, Animal mob) {
        boolean alone = !mob.isPassenger() && !mob.isVehicle() && !mob.isLeashed();
        if (!alone || !mob.isAlive() || mob.isRemoved() || mob.isNoAi() || mob.noPhysics || mob.isNoGravity()
                || mob.isSleeping() || mob.isUsingItem()) {
            return false;
        }

        boolean grown = mob.getAge() == 0 && !mob.isInLove() && mob.getForcedAgeTimer() == 0;
        boolean unharmed = mob.getLastDamageSource() == null && !mob.isOnFire() && mob.getTicksFrozen() == 0
                && mob.getActiveEffects().isEmpty() && mob.getArrowCount() == 0 && mob.getStingerCount() == 0;
        boolean dry = !mob.isInLiquid() && !mob.isInPowderSnow && !mob.wasInPowderSnow;
        // Vanilla's tick takes over changed attributes.
        if (!grown || !unharmed || !dry || !mob.getAttributes().getAttributesToUpdate().isEmpty()) {
            return false;
        }

        // A jockey's chicken lays no eggs, and despawns.
        if (mob instanceof Chicken chicken && chicken.isChickenJockey()) {
            return false;
        }

        // A giant would be missed by the searches of those around it, and contacts know no teams.
        if (!MobCells.fits(mob.getBbWidth(), mob.getBbHeight()) || !isPushedByAll(mob)) {
            return false;
        }

        for (EquipmentSlot slot : EquipmentSlot.VALUES) {
            if (mob.hasItemInSlot(slot)) {
                return false;
            }
        }
        return level.getWorldBorder().getDistanceToBorder(mob) > BORDER_DISTANCE;
    }

    /** Whether no team keeps the mob from pushing others and from being pushed. */
    private static boolean isPushedByAll(Animal mob) {
        Team team = mob.getTeam();
        return team == null || team.getCollisionRule() == Team.CollisionRule.ALWAYS;
    }

    /** Whether nothing near the mob asks for what its turns can't do. Looks at players and entities. */
    static boolean isUndisturbed(ServerLevel level, Animal mob, Onlookers onlookers) {
        return !onlookers.tempting()
                && level.getEntityCollisions(mob, mob.getBoundingBox().inflate(COLLIDER_DISTANCE)).isEmpty();
    }

    /** Whether the mob can have its first turn here. */
    static boolean canBegin(ServerLevel level, Animal mob, GroundTable ground) {
        if (!mob.onGround() || mob.isPanicking()) {
            return false;
        }
        // Sample halfway through the tick. At the start of the first tick its head is still up.
        if (mob instanceof Sheep sheep && sheep.getHeadEatPositionScale(0.5F) != 0.0F) {
            return false;
        }

        BlockPos feet = mob.blockPosition();
        BlockPos below = BlockPos.containing(mob.getX(), Mth.floor(mob.getY() - 1.0E-5), mob.getZ());
        return ground.isSupported(Block.getId(level.getBlockState(feet)))
                && ground.isSupported(Block.getId(level.getBlockState(below)));
    }
}
