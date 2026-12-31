package com.synsenetwork.vanadium.mixin.world.entity.item;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Two stacks lying together each try to merge with the other in the same tick, and several players may pick one up.
 * Each owns both sides and rechecks its condition, so no stack is counted twice or lost.
 */
@Mixin(ItemEntity.class)
public abstract class ItemEntityMixin {
    @WrapMethod(method = "tryToMerge")
    private void vanadium$mergeOnce(ItemEntity other, Operation<Void> original) {
        try (OwnershipScope scope = OwnershipScope.enterPair(other, Interactions.Write.PAIR)) {
            if (scope == null || ((ItemEntity) (Object) this).isMergable() && other.isMergable()) {
                original.call(other);
            }
        }
    }

    /**
     * Vanilla restores the count of a stack it has handed over whole. A player who was killed while they waited for the
     * item has dropped everything already.
     */
    @WrapMethod(method = "playerTouch")
    private void vanadium$pickUpOnce(Player player, Operation<Void> original) {
        ItemEntity self = (ItemEntity) (Object) this;
        try (OwnershipScope scope = OwnershipScope.enterPair(self, Interactions.Write.PAIR)) {
            if (scope == null || !self.isRemoved() && player.isAlive()) {
                original.call(player);
            }
        }
    }
}
