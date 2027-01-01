package com.synsenetwork.vanadium.mixin.world.entity.item;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Falling blocks landing on one spot in the same flat wave: the first fills it. For the others the placement fails,
 * which makes vanilla drop them as items, as when they land one after the other.
 */
@Mixin(FallingBlockEntity.class)
public abstract class FallingBlockEntityMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean vanadium$landInFreeSpot(Level level, BlockPos pos, BlockState landing, Operation<Boolean> original,
                                            @Local BlockState replaced) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            if (scoped && level.getBlockState(pos) != replaced) {
                return false;
            }
            return original.call(level, pos, landing);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
