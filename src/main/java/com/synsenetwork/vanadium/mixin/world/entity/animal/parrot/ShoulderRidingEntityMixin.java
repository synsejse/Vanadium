package com.synsenetwork.vanadium.mixin.world.entity.animal.parrot;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.animal.parrot.ShoulderRidingEntity;
import org.spongepowered.asm.mixin.Mixin;

/** A parrot lands on a shoulder in one step. */
@Mixin(ShoulderRidingEntity.class)
public abstract class ShoulderRidingEntityMixin {
    /**
     * A parrot lands: the player gets a copy of it, and it leaves the level. Meanwhile nobody may kill either of them,
     * no other parrot take the same shoulder, and the player's own tick not set down who already sits there.
     */
    @WrapMethod(method = "setEntityOnShoulder")
    private boolean vanadium$landOneAtATime(ServerPlayer player, Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().enterPair(player, Interactions.Write.PAIR)) {
            return original.call(player);
        }

        try {
            return ((ShoulderRidingEntity) (Object) this).isAlive() && player.isAlive() && original.call(player);
        } finally {
            vanadium.interactions().exitPair();
        }
    }
}
