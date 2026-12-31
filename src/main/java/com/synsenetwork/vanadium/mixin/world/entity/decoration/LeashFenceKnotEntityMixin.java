package com.synsenetwork.vanadium.mixin.world.entity.decoration;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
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
        try (OwnershipScope _ = OwnershipScope.enterShared(EntityOwnership.Write.OTHER)) {
            return original.call(level, pos);
        }
    }
}
