package com.synsenetwork.vanadium.mixin.world.entity.player;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

/** A riptide attack owns both sides. */
@Mixin(Player.class)
public abstract class PlayerMixin {
    /** A riptide trident's hit reads and changes both sides. */
    @WrapMethod(method = "doAutoAttackOnTouch")
    private void vanadium$ownTarget(LivingEntity target, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterPair(target, Interactions.Write.HURT);
        try {
            original.call(target);
        } finally {
            if (scoped) {
                vanadium.interactions().exitPair();
            }
        }
    }
}
