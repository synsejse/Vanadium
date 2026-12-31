package com.synsenetwork.vanadium.mixin.world.entity.animal.golem;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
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
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            if (scoped && !level.isEmptyBlock(pos)) {
                ci.cancel();
                return false;
            }
            return original.call(level, pos, snow);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
