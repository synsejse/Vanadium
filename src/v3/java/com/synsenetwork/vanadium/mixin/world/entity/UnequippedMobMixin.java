package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.synsenetwork.vanadium.mob.EquipmentAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla looks into every equipment slot for enchantments in each tick. A mob with turns of its own hardly ever has
 * anything in one, as equipment gives it back to vanilla.
 */
@Mixin(LivingEntity.class)
public abstract class UnequippedMobMixin implements EquipmentAccess {
    @Shadow
    @Final
    protected EntityEquipment equipment;

    /** {@link EntityEquipmentMixin} keeps this from looking at the slots of a mob that never had anything in one. */
    @Override
    public boolean vanadium$isUnequipped() {
        return this.equipment.isEmpty();
    }

    /** Asks again, as the mob can have got something since its turns' part of the tick began. */
    @WrapWithCondition(method = "baseTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/enchantment/EnchantmentHelper;tickEffects("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;)V"))
    private boolean vanadium$canBeEnchanted(ServerLevel level, LivingEntity entity) {
        WorldSimulation simulation = WorldSimulation.of(level);
        return simulation == null || !simulation.mobs().isTicking(entity) || !this.vanadium$isUnequipped();
    }
}
