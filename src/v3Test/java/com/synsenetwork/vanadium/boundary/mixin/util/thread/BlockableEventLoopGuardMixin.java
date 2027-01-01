package com.synsenetwork.vanadium.boundary.mixin.util.thread;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A worker would run the server thread's tasks here, or wait for them. */
@Mixin(BlockableEventLoop.class)
public abstract class BlockableEventLoopGuardMixin {
    @Inject(method = "managedBlock", at = @At("HEAD"))
    private void vanadium$guardWait(CallbackInfo ci) {
        WorkerBoundary.keepOut("BlockableEventLoop.managedBlock");
    }
}
