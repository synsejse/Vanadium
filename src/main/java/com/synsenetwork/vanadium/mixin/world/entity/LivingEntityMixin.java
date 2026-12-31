package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.ForeignWrite;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import com.synsenetwork.vanadium.entity.LineOfSightFastPath;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Supplier;

/**
 * Scopes around what other ticks do to a living entity ({@link EntityOwnership}), and a line of sight that allocates
 * nothing ({@link LineOfSightFastPath}).
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin extends Entity {
    public LivingEntityMixin(EntityType<?> type, Level world) {
        super(type, world);
    }

    /** Whoever breaks a creaking's heart kills it past {@code hurtServer}, where every other death happens. */
    @WrapMethod(method = "die")
    private void vanadium$die(DamageSource source, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter(this, ForeignWrite.HURT)) {
            original.call(source);
        }
    }

    /** Who stays on the death screen leaves the level after a second. A level's players do not change during a wave. */
    @WrapOperation(method = "tickDeath", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;remove("
                    + "Lnet/minecraft/world/entity/Entity$RemovalReason;)V"))
    private void vanadium$leaveAfterWave(LivingEntity dead, Entity.RemovalReason reason, Operation<Void> original) {
        if (!(dead instanceof ServerPlayer)) {
            original.call(dead, reason);
            return;
        }

        CurrentWave.runAfterParallelWave(() -> {
            if (!dead.isRemoved()) {
                original.call(dead, reason);
            }
        });
    }

    /** Works out the new velocity from the old one. */
    @WrapMethod(method = "knockback(DDDLnet/minecraft/world/damagesource/DamageSource;FZ)V")
    private void vanadium$knockback(double power, double x, double z, DamageSource source, float damage,
                                    boolean comesFromEffect, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter(this, ForeignWrite.VELOCITY)) {
            original.call(power, x, z, source, damage, comesFromEffect);
        }
    }

    @WrapMethod(method = "addEffect("
            + "Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)Z")
    private boolean vanadium$addEffect(MobEffectInstance effect, Entity source, Operation<Boolean> original) {
        return this.vanadium$changeEffects(() -> original.call(effect, source));
    }

    @WrapMethod(method = "forceAddEffect")
    private void vanadium$forceAddEffect(MobEffectInstance effect, Entity source, Operation<Void> original) {
        this.vanadium$changeEffects(() -> original.call(effect, source));
    }

    @WrapMethod(method = "removeEffect")
    private boolean vanadium$removeEffect(Holder<MobEffect> effect, Operation<Boolean> original) {
        return this.vanadium$changeEffects(() -> original.call(effect));
    }

    /**
     * Effects given by another entity's tick (stings, auras) wait for this one's. Block entities reach further than
     * their regions are apart: all beacons of a level give their effects in the same tick, to players up to 50 blocks
     * away.
     */
    @Unique
    private <T> T vanadium$changeEffects(Supplier<T> change) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.ownership().isActive()) {
            synchronized (this) {
                return change.get();
            }
        }
        try (OwnershipScope _ = OwnershipScope.enter(this, ForeignWrite.OTHER)) {
            return change.get();
        }
    }

    /** Two of the wither's victims dying on one block: the first plants the rose, the second drops its own. */
    @WrapMethod(method = "createWitherRose")
    private void vanadium$createWitherRose(LivingEntity killer, Operation<Void> original) {
        boolean plants = killer instanceof WitherBoss;
        try (OwnershipScope _ = plants ? OwnershipScope.enterShared(ForeignWrite.BLOCK) : null) {
            original.call(killer);
        }
    }

    /** Projectiles attribute hits back to their shooter while both may tick in the same flat wave. */
    @WrapMethod(method = "setLastHurtMob")
    private void vanadium$setLastHurtMob(Entity target, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter(this, ForeignWrite.OTHER)) {
            original.call(target);
        }
    }

    /**
     * Allocation-free exact DDA raycast for line-of-sight checks. Runs vanilla's method instead while
     * {@code fastPaths} is off, if fluids are in the way (vanilla never asks so) or if a custom Level overrides
     * {@code clip}.
     */
    @WrapMethod(method = "hasLineOfSight(Lnet/minecraft/world/entity/Entity;"
            + "Lnet/minecraft/world/level/ClipContext$Block;Lnet/minecraft/world/level/ClipContext$Fluid;D)Z")
    private boolean vanadium$hasLineOfSight(
            Entity target,
            ClipContext.Block block,
            ClipContext.Fluid fluid,
            double targetY,
            Operation<Boolean> original) {
        Level level = this.level();
        if (!Vanadium.config().fastPaths || fluid != ClipContext.Fluid.NONE
                || !LineOfSightFastPath.usesDefaultClip(level)) {
            return original.call(target, block, fluid, targetY);
        }
        if (target.level() != level) {
            return false;
        }
        return LineOfSightFastPath.hasLineOfSight((LivingEntity) (Object) this, level, target, block, targetY);
    }
}
