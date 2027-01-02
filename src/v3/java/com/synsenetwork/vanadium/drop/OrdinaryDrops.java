package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.mixin.world.entity.EntityMovementsAccessor;
import com.synsenetwork.vanadium.mob.EntityMaintenanceAccess;
import com.synsenetwork.vanadium.pickup.ItemEntityAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.border.WorldBorder;

/**
 * Which items on the ground can have turns of their own, and when: those that fall, slide or lie where it is dry.
 * Everything else, such as items that burn, float, ride, hang in a cobweb or are stuck in a block, is vanilla's. Server
 * thread.
 */
public final class OrdinaryDrops {
    /** How far from the world border, in blocks: more than an item gets before the server thread looks again. */
    private static final double BORDER_DISTANCE = 16.0;

    private OrdinaryDrops() {
    }

    /** Whether the item is in a state that its turns know. The blocks around it are the turns' matter. */
    static boolean isSuitable(WorldBorder border, ItemEntity item) {
        return !item.getItem().isEmpty() && item.getAge() < DropTimers.LIFETIME && movesFreely(border, item);
    }

    /** Whether an item or an experience orb is there, dry, and moved by nothing but what its turns know. */
    public static boolean movesFreely(WorldBorder border, Entity entity) {
        if (entity.isRemoved() || entity.isPassenger() || entity.isVehicle() || entity.noPhysics
                || entity.isNoGravity()) {
            return false;
        }

        boolean isDry = !entity.isInWater() && !entity.isInLava() && !entity.isInPowderSnow
                && !entity.wasInPowderSnow;
        boolean isFree = entity.getRemainingFireTicks() <= 0 && entity.portalProcess == null
                && ((EntityMovementsAccessor) entity).vanadium$stuckSpeedMultiplier().lengthSqr() == 0.0;
        return isDry && isFree && border.getDistanceToBorder(entity) > BORDER_DISTANCE;
    }

    /** Whether vanilla's {@code baseTick} would only take notes where the blocks around the entity do nothing to it. */
    static boolean isRoutine(Entity entity) {
        return !entity.isOnPortalCooldown()
                && ((EntityMaintenanceAccess) entity).vanadium$isRoutineEntity();
    }

    public static DropSize sizeOf(Entity entity) {
        return new DropSize(entity.getBbWidth(), entity.getBbHeight());
    }

    public static DropPose poseOf(Entity entity) {
        return new DropPose(entity.position(), entity.getDeltaMovement(), entity.onGround(),
                entity.horizontalCollision, entity.fallDistance);
    }

    static DropTimers timersOf(ItemEntity item) {
        return new DropTimers(item.getAge(), ((ItemEntityAccess) item).vanadium$pickupDelay());
    }
}
