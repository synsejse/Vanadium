package com.synsenetwork.vanadium.mixin.world.entity.projectile.arrow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Two players standing on one grounded arrow can both call {@code playerTouch} in the same flat entity wave while
 * the arrow itself may also be ticking. Own both entities and recheck removal so the arrow is picked up at most once.
 */
@Mixin(AbstractArrow.class)
public abstract class AbstractArrowMixin {
    @WrapMethod(method = "playerTouch")
    private void vanadium$pickupOnce(Player player, Operation<Void> original) {
        if (Interactions.active && Interactions.enterPair((Entity) (Object) this, Interactions.Write.PAIR)) {
            try {
                if (!((Entity) (Object) this).isRemoved()) original.call(player);
            } finally {
                Interactions.exitPair();
            }
        } else {
            original.call(player);
        }
    }
}
