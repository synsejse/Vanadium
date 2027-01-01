package com.synsenetwork.vanadium.boundary.mixin.world.level.block.entity;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Every change of a live container ends here. */
@Mixin(BlockEntity.class)
public abstract class BlockEntityGuardMixin {
    @Inject(method = "setChanged()V", at = @At("HEAD"))
    private void vanadium$guardChange(CallbackInfo ci) {
        WorkerBoundary.keepOut("BlockEntity.setChanged");
    }
}
