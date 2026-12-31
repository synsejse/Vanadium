package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * Several mobs can reach for one item in the same tick while the item merges into another. Whatever {@code pickUpItem}
 * override runs, it owns the mob and the item, and is skipped when the item is already gone or empty, or the mob was
 * killed while it waited. Raiders also take their banner from a goal.
 */
@Mixin(value = Mob.class, targets = "net.minecraft.world.entity.raid.Raider$ObtainRaidLeaderBannerGoal")
public abstract class PickUpItemMixin {
    @WrapOperation(method = {"aiStep", "tick"}, at = @At(value = "INVOKE", target = "pickUpItem("
            + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/item/ItemEntity;)V"))
    private void vanadium$takeItemOnce(@Coerce Mob mob, ServerLevel level, ItemEntity item, Operation<Void> original) {
        try (OwnershipScope scope = OwnershipScope.enterPair(item, EntityOwnership.Write.PAIR)) {
            if (scope == null || mob.isAlive() && !item.isRemoved() && !item.getItem().isEmpty()) {
                original.call(mob, level, item);
            }
        }
    }
}
