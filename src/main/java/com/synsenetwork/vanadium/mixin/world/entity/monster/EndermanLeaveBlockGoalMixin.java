package com.synsenetwork.vanadium.mixin.world.entity.monster;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Endermen placing at one spot in the same flat wave: the first fills it, the others keep their block. Whoever is
 * killed while waiting for its turn drops what it holds, so its hands are empty by then.
 */
@Mixin(targets = "net.minecraft.world.entity.monster.Enderman$EndermanLeaveBlockGoal")
public abstract class EndermanLeaveBlockGoalMixin {
    @Shadow
    @Final
    private Enderman enderman;

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate("
                    + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean vanadium$placeInFreeSpot(Level level, BlockPos pos, BlockState placed, Operation<Boolean> original,
                                             @Cancellable CallbackInfo ci) {
        BlockState carried = this.enderman.getCarriedBlock();
        this.enderman.setCarriedBlock(null);
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.BLOCK);
        try {
            if (!scoped || level.getBlockState(pos).isAir()) {
                return original.call(level, pos, placed);
            }
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
        if (this.enderman.isDeadOrDying()) {
            Block.popResource(level, pos, new ItemStack(carried.getBlock()));
        } else {
            this.enderman.setCarriedBlock(carried);
        }
        ci.cancel();
        return false;
    }
}
