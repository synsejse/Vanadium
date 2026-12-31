package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

/** A spear's hit hurts, pushes and dismounts, and works out the push from the target's movement before the hit. */
@Mixin({LivingEntity.class, Player.class})
public abstract class StabAttackMixin {
    @WrapMethod(method = "stabAttack")
    private boolean vanadium$ownTarget(EquipmentSlot slot, Entity target, float damage, boolean dealsDamage,
                                       boolean dealsKnockback, boolean dismounts, Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterPair(target, Interactions.Write.HURT);
        try {
            return original.call(slot, target, damage, dealsDamage, dealsKnockback, dismounts);
        } finally {
            if (scoped) {
                vanadium.interactions().exitPair();
            }
        }
    }
}
