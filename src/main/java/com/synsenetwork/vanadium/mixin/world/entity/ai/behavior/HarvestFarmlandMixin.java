package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.HarvestFarmland;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Farmers planting one spot in the same flat wave: the first plants it, the others keep their seed. */
@Mixin(HarvestFarmland.class)
public abstract class HarvestFarmlandMixin {
    @WrapOperation(method = "tick(Lnet/minecraft/server/level/ServerLevel;"
            + "Lnet/minecraft/world/entity/npc/villager/Villager;J)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlockAndUpdate("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean vanadium$plantInFreeSpot(ServerLevel level, BlockPos pos, BlockState crop,
                                             Operation<Boolean> original, @Cancellable CallbackInfo ci) {
        try (OwnershipScope scope = OwnershipScope.enterShared(Interactions.Write.BLOCK)) {
            if (scope != null && !level.getBlockState(pos).isAir()) {
                ci.cancel();
                return false;
            }
            return original.call(level, pos, crop);
        }
    }
}
