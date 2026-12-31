package com.synsenetwork.vanadium.mixin.world.entity.projectile.arrow;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.chunk.TravellerAccess;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import com.synsenetwork.vanadium.mixin.world.entity.projectile.ProjectileTravelMixin;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** An arrow is picked up once, and hits nothing on its way through a portal. */
@Mixin(AbstractArrow.class)
public abstract class AbstractArrowMixin {
    /** As in {@link ProjectileTravelMixin}. */
    @ModifyExpressionValue(method = "stepMoveAndHit", at = @At(value = "INVOKE", target = "isAlive()Z"))
    private boolean vanadium$hitNothingOnTheWay(boolean alive) {
        return alive && !((TravellerAccess) this).vanadium$isTravelling();
    }

    /**
     * Two players standing on one grounded arrow can both call {@code playerTouch} in the same flat entity wave while
     * the arrow itself may also be ticking. Own both entities and recheck removal so the arrow is picked up at most
     * once.
     */
    @WrapMethod(method = "playerTouch")
    private void vanadium$pickupOnce(Player player, Operation<Void> original) {
        try (OwnershipScope scope = OwnershipScope.enterPair((Entity) (Object) this, Interactions.Write.PAIR)) {
            if (scope == null || !((Entity) (Object) this).isRemoved() && player.isAlive()) {
                original.call(player);
            }
        }
    }
}
