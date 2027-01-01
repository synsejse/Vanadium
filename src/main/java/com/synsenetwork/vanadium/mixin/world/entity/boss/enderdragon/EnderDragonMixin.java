package com.synsenetwork.vanadium.mixin.world.entity.boss.enderdragon;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import org.spongepowered.asm.mixin.Mixin;

/** The dragon's parts share its health. */
@Mixin(EnderDragon.class)
public abstract class EnderDragonMixin {
    /** Arrows hit the dragon's parts, and what they do adds up in the dragon. */
    @WrapMethod(method = "hurt(Lnet/minecraft/server/level/ServerLevel;"
            + "Lnet/minecraft/world/entity/boss/enderdragon/EnderDragonPart;"
            + "Lnet/minecraft/world/damagesource/DamageSource;F)Z")
    private boolean vanadium$hurtOneAtATime(ServerLevel level, EnderDragonPart part, DamageSource source, float damage,
                                            Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null
                && vanadium.interactions().enter((Entity) (Object) this, Interactions.Write.HURT);
        try {
            return original.call(level, part, source, damage);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
