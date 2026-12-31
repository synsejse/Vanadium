package com.synsenetwork.vanadium.mixin.world.entity.animal.rabbit;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A rabbit does not bring back a carrot plant that somebody else has taken while it waited for its turn. */
@Mixin(targets = "net.minecraft.world.entity.animal.rabbit.Rabbit$RaidGardenGoal")
public abstract class RaidGardenGoalMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlock("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z"))
    private boolean vanadium$eatWhatIsThere(Level level, BlockPos pos, BlockState eaten, int flags,
                                            Operation<Boolean> original, @Local BlockState found,
                                            @Cancellable CallbackInfo ci) {
        try (OwnershipScope scope = OwnershipScope.enterShared(EntityOwnership.Write.BLOCK)) {
            if (scope != null && level.getBlockState(pos) != found) {
                ci.cancel();
                return false;
            }
            return original.call(level, pos, eaten, flags);
        }
    }
}
