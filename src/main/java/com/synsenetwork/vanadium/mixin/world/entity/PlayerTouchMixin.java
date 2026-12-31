package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Several players can reach one item, orb or arrow in the same tick, and items and orbs may be merging into others
 * then. The first gets it. Whoever was killed while they waited for it has dropped everything already, so what vanilla
 * gives them would come on top.
 */
@Mixin({AbstractArrow.class, ExperienceOrb.class, ItemEntity.class})
public abstract class PlayerTouchMixin {
    @WrapMethod(method = "playerTouch")
    private void vanadium$pickUpOnce(Player player, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        try (OwnershipScope scope = OwnershipScope.enterPair(self, EntityOwnership.Write.PAIR)) {
            if (scope == null || !self.isRemoved() && player.isAlive()) {
                original.call(player);
            }
        }
    }
}
