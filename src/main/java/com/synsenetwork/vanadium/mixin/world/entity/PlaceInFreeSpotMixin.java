package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.ai.behavior.HarvestFarmland;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A snow golem leaves no snow, a farmer plants nothing and a turtle lays no eggs in place of a block that somebody has
 * placed while they waited for their turn.
 */
@Mixin(value = {HarvestFarmland.class, SnowGolem.class},
        targets = "net.minecraft.world.entity.animal.turtle.Turtle$TurtleLayEggGoal")
public abstract class PlaceInFreeSpotMixin {
    @WrapOperation(method = {"aiStep", "tick()V", "tick(Lnet/minecraft/server/level/ServerLevel;"
            + "Lnet/minecraft/world/entity/npc/villager/Villager;J)V"}, at = @At(value = "INVOKE",
            target = "setBlockAndUpdate("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean vanadium$placeInFreeSpot(@Coerce Level level, BlockPos pos, BlockState placed,
                                             Operation<Boolean> original, @Cancellable CallbackInfo ci) {
        try (OwnershipScope scope = OwnershipScope.enterShared(EntityOwnership.Write.BLOCK)) {
            if (scope != null && !level.isEmptyBlock(pos)) {
                ci.cancel();
                return false;
            }
            return original.call(level, pos, placed);
        }
    }
}
