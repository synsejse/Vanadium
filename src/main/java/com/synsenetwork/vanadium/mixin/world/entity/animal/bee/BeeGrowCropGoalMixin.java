package com.synsenetwork.vanadium.mixin.world.entity.animal.bee;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A bee does not bring back a crop that somebody else has harvested while it waited for its turn. */
@Mixin(targets = "net.minecraft.world.entity.animal.bee.Bee$BeeGrowCropGoal")
public abstract class BeeGrowCropGoalMixin {
    /** Cave vines have grown by now. */
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean vanadium$growWhatIsThere(Level level, BlockPos pos, BlockState grown, Operation<Boolean> original,
                                             @Local(ordinal = 0) BlockState found, @Cancellable CallbackInfo ci) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            BlockState now = level.getBlockState(pos);
            if (scoped && now != found && now != grown) {
                ci.cancel();
                return false;
            }
            return original.call(level, pos, grown);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
