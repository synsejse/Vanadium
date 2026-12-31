package com.synsenetwork.vanadium.mixin.world.entity.animal.golem;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A snow golem leaves no snow in place of a block that somebody has placed while it waited for its turn. */
@Mixin(SnowGolem.class)
public abstract class SnowGolemMixin {
    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean vanadium$snowOnFreeSpot(Level level, BlockPos pos, BlockState snow, Operation<Boolean> original,
                                            @Cancellable CallbackInfo ci) {
        try (OwnershipScope scope = OwnershipScope.enterShared(Interactions.Write.BLOCK)) {
            if (scope != null && !level.isEmptyBlock(pos)) {
                ci.cancel();
                return false;
            }
            return original.call(level, pos, snow);
        }
    }
}
