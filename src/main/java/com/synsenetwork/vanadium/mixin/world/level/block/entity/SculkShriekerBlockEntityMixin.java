package com.synsenetwork.vanadium.mixin.world.level.block.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.SculkShriekerBlockEntity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

/** One shriek warns every player near. */
@Mixin(SculkShriekerBlockEntity.class)
public abstract class SculkShriekerBlockEntityMixin {
    /**
     * Two shriekers, or two who step on one, in the same tick: the first warns every player near, the second finds them
     * warned.
     */
    @WrapMethod(method = "tryShriek")
    private void vanadium$warnOneAtATime(ServerLevel level, @Nullable ServerPlayer player, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.EVENT);
        try {
            original.call(level, player);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
