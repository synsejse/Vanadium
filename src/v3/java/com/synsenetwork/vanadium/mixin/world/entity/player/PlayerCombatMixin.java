package com.synsenetwork.vanadium.mixin.world.entity.player;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.combat.AttackingPlayerAccess;
import com.synsenetwork.vanadium.combat.Blow;
import com.synsenetwork.vanadium.combat.LandingBlow;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Vanilla works a hit out while it carries it out. Here a turn may have done the first part since the click. */
@Mixin(Player.class)
public abstract class PlayerCombatMixin implements AttackingPlayerAccess {
    /** Null outside an attack that began as a strike. */
    @Unique
    private @Nullable LandingBlow vanadium$strike;

    @Shadow
    protected abstract boolean canCriticalAttack(Entity entity);

    @Shadow
    protected abstract boolean isSweepAttack(boolean fullStrengthAttack, boolean criticalAttack,
            boolean knockbackAttack);

    @Override
    public boolean vanadium$canCritical(Entity target) {
        return this.canCriticalAttack(target);
    }

    @Override
    public boolean vanadium$canSweep() {
        return this.isSweepAttack(true, false, false);
    }

    @Override
    public void vanadium$setStrike(@Nullable LandingBlow strike) {
        this.vanadium$strike = strike;
    }

    /** Null if vanilla works it out. */
    @Unique
    private @Nullable Blow vanadium$blow() {
        LandingBlow strike = this.vanadium$strike;
        return strike == null ? null : strike.blow();
    }

    /** The click has used the charge up, and the client's punch behind it as well. */
    @WrapMethod(method = "getAttackStrengthScale")
    private float vanadium$chargeAtClick(float offset, Operation<Float> original) {
        LandingBlow strike = this.vanadium$strike;
        return strike == null ? original.call(offset) : strike.charge();
    }

    /** It would take away what has charged since the click. */
    @WrapMethod(method = "onAttack")
    private void vanadium$keepCharge(Operation<Void> original) {
        if (this.vanadium$strike == null) {
            original.call();
        }
    }

    @WrapOperation(method = "attack", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Player;isSprinting()Z"))
    private boolean vanadium$sprintAtClick(Player player, Operation<Boolean> original) {
        Blow blow = this.vanadium$blow();
        return blow == null ? original.call(player) : blow.sprintHit();
    }

    @WrapMethod(method = "canCriticalAttack")
    private boolean vanadium$takeCritical(Entity entity, Operation<Boolean> original) {
        Blow blow = this.vanadium$blow();
        return blow == null ? original.call(entity) : blow.critical();
    }

    @WrapMethod(method = "isSweepAttack")
    private boolean vanadium$takeSweep(boolean fullStrengthAttack, boolean criticalAttack, boolean knockbackAttack,
            Operation<Boolean> original) {
        Blow blow = this.vanadium$blow();
        return blow == null ? original.call(fullStrengthAttack, criticalAttack, knockbackAttack) : blow.sweep();
    }

    @WrapOperation(method = "attack", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;hurtOrSimulate("
                    + "Lnet/minecraft/world/damagesource/DamageSource;F)Z"))
    private boolean vanadium$takeDamage(Entity entity, DamageSource source, float damage,
            Operation<Boolean> original) {
        Blow blow = this.vanadium$blow();
        return original.call(entity, source, blow == null ? damage : blow.damage());
    }
}
