package com.synsenetwork.vanadium.mixin.world.entity.projectile;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.SmallFireball;
import net.minecraft.world.phys.EntityHitResult;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A burning projectile ignites its target before it hurts it, and puts back how long the target burned before when that
 * does nothing, which is so for the second of two hits. In the same instant both read that the target did not burn, and
 * the second put out the fire of the first.
 */
@Mixin({AbstractArrow.class, SmallFireball.class})
public abstract class ProjectileHitMixin {
    @WrapMethod(method = "onHitEntity")
    private void vanadium$hitOneAtATime(EntityHitResult hit, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enter(hit.getEntity(), Interactions.Write.HURT);
        try {
            original.call(hit);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
