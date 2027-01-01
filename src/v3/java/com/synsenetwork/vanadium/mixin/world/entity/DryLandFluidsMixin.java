package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityFluidInteraction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/**
 * Vanilla looks for fluids around every entity in each tick. Around a mob with turns of its own, its turn has looked
 * already.
 */
@Mixin(EntityFluidInteraction.class)
public abstract class DryLandFluidsMixin {
    @Shadow
    @Final
    private List<?> fluidTrackers;

    /** Vanilla has to clear what is left of a fluid that the entity was in before. Without any, nothing would change. */
    @WrapMethod(method = "update")
    private boolean vanadium$skipDryLand(Entity entity, boolean ignoreCurrent, Operation<Boolean> original) {
        if (this.fluidTrackers.isEmpty() && entity.level() instanceof ServerLevel level) {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null && simulation.mobs().isOnProvenLand(entity)) {
                return false;
            }
        }
        return original.call(entity, ignoreCurrent);
    }
}
