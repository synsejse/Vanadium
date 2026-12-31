package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.TryLaySpawnOnFluidNearLand;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A frog lays no spawn into a block that somebody has placed while it waited for its turn. */
@Mixin(TryLaySpawnOnFluidNearLand.class)
public abstract class TryLaySpawnOnFluidNearLandMixin {
    /** It ends as if there were no place, and the frog keeps looking. */
    @WrapOperation(method = "lambda$create$2", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlockAndUpdate("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private static boolean vanadium$layInFreeSpot(ServerLevel level, BlockPos pos, BlockState spawn,
                                                  Operation<Boolean> original,
                                                  @Cancellable CallbackInfoReturnable<Boolean> cir) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            if (scoped && !level.isEmptyBlock(pos)) {
                cir.setReturnValue(true);
                return false;
            }
            return original.call(level, pos, spawn);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
