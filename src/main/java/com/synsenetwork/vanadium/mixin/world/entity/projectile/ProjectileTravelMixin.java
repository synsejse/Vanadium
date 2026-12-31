package com.synsenetwork.vanadium.mixin.world.entity.projectile;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.synsenetwork.vanadium.chunk.PortalTravelAccess;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import net.minecraft.world.entity.projectile.ThrowableProjectile;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A projectile that touches a portal on its way to what it is about to hit has left when it would hit it. It still
 * waits here, and an ender pearl that hit the bedrock behind a gateway would leave its owner hanging in the air in
 * front of it.
 */
@Mixin({AbstractArrow.class, AbstractHurtingProjectile.class, FireworkRocketEntity.class, ShulkerBullet.class,
        ThrowableProjectile.class})
public abstract class ProjectileTravelMixin {
    /** An arrow hits in {@code stepMoveAndHit}. In its {@code tick} it only asks whether it still lies there. */
    @ModifyExpressionValue(method = {"tick", "stepMoveAndHit"}, at = @At(value = "INVOKE", target = "isAlive()Z"))
    private boolean vanadium$hitNothingOnTheWay(boolean alive) {
        return alive && !((PortalTravelAccess) this).vanadium$isTravelling();
    }
}
