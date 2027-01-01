package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.mixin.world.entity.EntityMovementsAccessor;
import com.synsenetwork.vanadium.mob.EntityMaintenanceAccess;
import com.synsenetwork.vanadium.pickup.ItemEntityAccess;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.border.WorldBorder;

/**
 * Which items on the ground can have turns of their own, and when: those that fall, slide or lie where it is dry.
 * Everything else, such as items that burn, float, ride, hang in a cobweb or are stuck in a block, is vanilla's. Server
 * thread.
 */
final class OrdinaryDrops {
    /** How far from the world border, in blocks: more than an item gets before the server thread looks again. */
    private static final double BORDER_DISTANCE = 16.0;

    private OrdinaryDrops() {
    }

    /** Whether the item is in a state that its turns know. The blocks around it are the turns' matter. */
    static boolean isSuitable(WorldBorder border, ItemEntity item) {
        if (item.isRemoved() || item.getItem().isEmpty() || item.getAge() >= DropTimers.LIFETIME
                || item.isPassenger() || item.isVehicle() || item.noPhysics || item.isNoGravity()) {
            return false;
        }

        boolean isDry = !item.isInWater() && !item.isInLava() && !item.isInPowderSnow && !item.wasInPowderSnow;
        boolean isFree = item.getRemainingFireTicks() <= 0 && item.portalProcess == null
                && ((EntityMovementsAccessor) item).vanadium$stuckSpeedMultiplier().lengthSqr() == 0.0;
        return isDry && isFree && border.getDistanceToBorder(item) > BORDER_DISTANCE;
    }

    /** Whether vanilla's {@code baseTick} would only take notes where the blocks around the item do nothing to it. */
    static boolean isRoutine(ItemEntity item) {
        return !item.isOnPortalCooldown()
                && ((EntityMaintenanceAccess) item).vanadium$isRoutineEntity();
    }

    static DropSize sizeOf(ItemEntity item) {
        return new DropSize(item.getBbWidth(), item.getBbHeight());
    }

    static DropPose poseOf(ItemEntity item) {
        return new DropPose(item.position(), item.getDeltaMovement(), item.onGround(), item.horizontalCollision,
                item.fallDistance);
    }

    static DropTimers timersOf(ItemEntity item) {
        return new DropTimers(item.getAge(), ((ItemEntityAccess) item).vanadium$pickupDelay());
    }
}
