package com.synsenetwork.vanadium.mixin.world.entity.projectile;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ProjectileDeflection;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Protects projectile redirection (another entity mutating this projectile's velocity and owner) and block-hit
 * callbacks ({@code BlockState.onProjectileHit}, which can ring bells, wobble pots, or trigger target blocks)
 * during the flat entity wave.
 */
@Mixin(Projectile.class)
public abstract class ProjectileMixin {
    @WrapMethod(method = "deflect(Lnet/minecraft/world/entity/projectile/ProjectileDeflection;"
            + "Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/EntityReference;"
            + "ZLnet/minecraft/world/phys/Vec3;)Z")
    private boolean vanadium$deflect(
            ProjectileDeflection deflection,
            Entity entity,
            EntityReference<Entity> newOwner,
            boolean byAttack,
            Vec3 scale,
            Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null
                && vanadium.interactions().enter((Entity) (Object) this, Interactions.Write.OTHER);
        try {
            return original.call(deflection, entity, newOwner, byAttack, scale);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }

    @WrapMethod(method = "onHitBlock")
    private void vanadium$onHitBlock(BlockHitResult hitResult, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            original.call(hitResult);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
