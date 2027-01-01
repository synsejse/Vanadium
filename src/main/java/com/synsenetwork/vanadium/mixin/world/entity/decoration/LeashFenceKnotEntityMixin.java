package com.synsenetwork.vanadium.mixin.world.entity.decoration;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Mobs loaded with a leash to one fence restore it in the same flat wave: the first creates the knot, the others find
 * it.
 */
@Mixin(LeashFenceKnotEntity.class)
public abstract class LeashFenceKnotEntityMixin {
    @WrapMethod(method = "getOrCreateKnot")
    private static LeashFenceKnotEntity vanadium$createOnce(Level level, BlockPos pos,
                                                            Operation<LeashFenceKnotEntity> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.OTHER);
        try {
            return original.call(level, pos);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
