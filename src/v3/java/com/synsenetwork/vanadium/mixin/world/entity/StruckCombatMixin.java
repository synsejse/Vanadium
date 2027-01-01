package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.combat.Blow;
import com.synsenetwork.vanadium.combat.LandingBlow;
import com.synsenetwork.vanadium.combat.Push;
import com.synsenetwork.vanadium.combat.StruckEntityAccess;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Vanilla works out what armour takes off a hit and where it throws the target. Here a turn may have done that. */
@Mixin(LivingEntity.class)
public abstract class StruckCombatMixin implements StruckEntityAccess {
    /** Null outside an attack that began as a strike on this entity. */
    @Unique
    private @Nullable LandingBlow vanadium$landingBlow;

    @Shadow
    protected float lastHurt;

    @Override
    public float vanadium$lastHurt() {
        return this.lastHurt;
    }

    @Override
    public void vanadium$setLandingBlow(@Nullable LandingBlow blow) {
        this.vanadium$landingBlow = blow;
    }

    /**
     * All that is taken off. Effects and enchantments follow in vanilla, of which a turn's target has none. Players
     * have a method of their own instead of this one. There vanilla takes the armour off itself, as it also wears the
     * pieces out, and one that breaks protects less at once.
     */
    @WrapOperation(method = "actuallyHurt", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;getDamageAfterArmorAbsorb("
                    + "Lnet/minecraft/world/damagesource/DamageSource;F)F"))
    private float vanadium$takeDealtDamage(LivingEntity entity, DamageSource source, float damage,
            Operation<Float> original) {
        LandingBlow landing = this.vanadium$landingBlow;
        Blow blow = landing == null ? null : landing.takeDamage();
        return blow == null ? original.call(entity, source, damage) : blow.dealt();
    }

    @WrapMethod(method = "knockback(DDDLnet/minecraft/world/damagesource/DamageSource;FZ)V")
    private void vanadium$takePush(double power, double x, double z, DamageSource source, float damage,
            boolean comesFromEffect, Operation<Void> original) {
        LandingBlow landing = this.vanadium$landingBlow;
        Push push = landing == null ? null : landing.takePush(comesFromEffect);
        if (push == null) {
            original.call(power, x, z, source, damage, comesFromEffect);
            return;
        }
        if (!push.isResisted()) {
            LivingEntity entity = (LivingEntity) (Object) this;
            entity.needsSync = true;
            entity.setDeltaMovement(push.apply(entity.getDeltaMovement(), entity.onGround()));
        }
    }
}
