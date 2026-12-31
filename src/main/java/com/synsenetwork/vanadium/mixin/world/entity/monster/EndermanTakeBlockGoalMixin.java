package com.synsenetwork.vanadium.mixin.world.entity.monster;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.llamalad7.mixinextras.sugar.Local;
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
 * Endermen reaching for one block in the same flat wave: the first takes it, the others leave empty-handed. Whoever was
 * killed meanwhile had nothing to drop yet, so the block drops here.
 */
@Mixin(targets = "net.minecraft.world.entity.monster.Enderman$EndermanTakeBlockGoal")
public abstract class EndermanTakeBlockGoalMixin {
    @Shadow
    @Final
    private Enderman enderman;

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;removeBlock(Lnet/minecraft/core/BlockPos;Z)Z"))
    private boolean vanadium$takeBlockOnce(Level level, BlockPos pos, boolean movedByPiston,
                                           Operation<Boolean> original, @Local BlockState seen,
                                           @Cancellable CallbackInfo ci) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().enterShared(Interactions.Write.BLOCK)) {
            return original.call(level, pos, movedByPiston);
        }

        boolean taken;
        try {
            taken = level.getBlockState(pos) == seen && original.call(level, pos, movedByPiston);
        } finally {
            vanadium.interactions().exit();
        }
        if (taken && this.enderman.isDeadOrDying()) {
            Block.popResource(level, pos, new ItemStack(seen.getBlock()));
            taken = false;
        }
        if (!taken) {
            ci.cancel();
        }
        return taken;
    }
}
