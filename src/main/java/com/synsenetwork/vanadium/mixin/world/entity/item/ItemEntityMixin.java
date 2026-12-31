package com.synsenetwork.vanadium.mixin.world.entity.item;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Two stacks lying together each try to merge with the other in the same tick, and several players may pick one up.
 * Each owns both sides and rechecks its condition, so no stack is counted twice or lost.
 */
@Mixin(ItemEntity.class)
public abstract class ItemEntityMixin {
    @WrapMethod(method = "tryToMerge")
    private void vanadium$mergeOnce(ItemEntity other, Operation<Void> original) {
        try (OwnershipScope scope = OwnershipScope.enterPair(other, EntityOwnership.Write.PAIR)) {
            if (scope == null || ((ItemEntity) (Object) this).isMergable() && other.isMergable()) {
                original.call(other);
            }
        }
    }
}
