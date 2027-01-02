package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.scores.Team;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Which mobs can have turns of their own, and when: grown pigs, cows, sheep and chickens without equipment on dry
 * ground, as long as they have nothing to do but stroll, look around, graze and lay eggs, and grown zombies,
 * creepers and skeletons with a plain bow, which also hunt players ({@link HostileMobs}). Everything else about them,
 * such as panic, breeding, riding, leashes, effects, teams that don't push everybody, dying and a creeper's fuse, is
 * vanilla's. Server thread.
 */
final class OrdinaryMobs {
    /** How far from the world border, in blocks. Its turns keep within {@link HostInput#RANGE} of a place near it. */
    private static final double BORDER_DISTANCE = 2.0 * HostInput.RANGE;

    /** How far away something solid, such as a boat, stops a mob from having its own turns, in blocks. */
    private static final double COLLIDER_DISTANCE = Neighbourhoods.REACH;

    private OrdinaryMobs() {
    }

    /** The entity if it is of a type that can have turns, else null. A mod's subclass may do something else. */
    static @Nullable Mob ofPortedType(Entity entity) {
        Class<?> type = entity.getClass();
        boolean ported = type == Pig.class || type == Cow.class || type == Sheep.class || type == Chicken.class
                || type == Zombie.class || type == Creeper.class || type == Skeleton.class;
        return ported ? (Mob) entity : null;
    }

    /**
     * Whether the mob is in a state that its turns know. Asked in every tick.
     *
     * @param border the level's, which vanilla looks up in the saved data each time
     */
    static boolean isSuitable(WorldBorder border, Mob mob) {
        boolean alone = !mob.isPassenger() && !mob.isVehicle() && !mob.isLeashed();
        if (!alone || !mob.isAlive() || mob.isRemoved() || mob.isNoAi() || mob.noPhysics || mob.isNoGravity()
                || mob.isSleeping() || mob.isUsingItem() && !(mob instanceof Skeleton)) {
            return false;
        }

        boolean ready = switch (mob) {
            case Animal animal -> animal.getAge() == 0 && !animal.isInLove() && animal.getForcedAgeTimer() == 0;
            case Monster monster -> HostileMobs.isSuitable(monster);
            default -> throw new IllegalArgumentException(mob + " is of no type that can have turns");
        };
        boolean unharmed = mob.getLastDamageSource() == null && mob.getRemainingFireTicks() <= 0
                && mob.getTicksFrozen() == 0 && mob.getActiveEffects().isEmpty() && mob.getArrowCount() == 0
                && mob.getStingerCount() == 0;
        boolean dry = !mob.isInLiquid() && !mob.isInPowderSnow && !mob.wasInPowderSnow;
        // Vanilla's tick takes over changed attributes.
        if (!ready || !unharmed || !dry || !mob.getAttributes().getAttributesToUpdate().isEmpty()) {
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

        return hasPortedEquipment(mob) && border.getDistanceToBorder(mob) > BORDER_DISTANCE;
    }

    /** Whether the mob has nothing on it but what its turns know, none of which has effects in a tick. */
    static boolean hasPortedEquipment(Mob mob) {
        return mob instanceof Skeleton skeleton ? Skeletons.hasPlainBow(skeleton)
                : ((EquipmentAccess) mob).vanadium$isUnequipped();
    }

    /**
     * Whether no team keeps the mob from pushing others and from being pushed. Without any team on the server this
     * looks up no name. Vanilla gives a tame animal the team of its owner, but none of the types with turns can be
     * tamed.
     */
    private static boolean isPushedByAll(Mob mob) {
        if (mob.level().getScoreboard().getPlayerTeams().isEmpty()) {
            return true;
        }

        Team team = mob.getTeam();
        return team == null || team.getCollisionRule() == Team.CollisionRule.ALWAYS;
    }

    /**
     * Whether nothing near the mob asks for what its turns can't do.
     *
     * @param outsiders the entities around it that have no turns. Those that have are not solid
     */
    static boolean isUndisturbed(Mob mob, Onlookers onlookers, List<Entity> outsiders) {
        if (onlookers.tempting()) {
            return false;
        }

        // As EntityGetter.getEntityCollisions, but it searches nothing.
        AABB reach = mob.getBoundingBox().inflate(COLLIDER_DISTANCE);
        for (int i = 0; i < outsiders.size(); i++) {
            Entity outsider = outsiders.get(i);
            if (outsider != mob && outsider.getBoundingBox().intersects(reach) && !outsider.isRemoved()
                    && !outsider.isSpectator() && mob.canCollideWith(outsider)) {
                return false;
            }
        }
        return true;
    }

    /** Whether the mob can have its first turn here. */
    static boolean canBegin(ServerLevel level, Mob mob, GroundTable ground) {
        // Vanilla finishes the shot of a skeleton that draws its bow.
        if (!mob.onGround() || mob.isUsingItem() || mob instanceof PathfinderMob walker && walker.isPanicking()) {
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
