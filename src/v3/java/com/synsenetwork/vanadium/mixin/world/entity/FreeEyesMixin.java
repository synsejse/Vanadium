package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla compares shapes around the eyes of every living entity in each tick, to find out whether it suffocates. For a
 * mob with turns of its own, its turn has looked already.
 */
@Mixin(LivingEntity.class)
public abstract class FreeEyesMixin {
    @WrapOperation(method = "baseTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;isInWall()Z"))
    private boolean vanadium$skipFreeEyes(LivingEntity entity, Operation<Boolean> original) {
        if (entity.level() instanceof ServerLevel level) {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null && simulation.mobs().isOnProvenLand(entity)) {
                return false;
            }
        }
        return original.call(entity);
    }
}
