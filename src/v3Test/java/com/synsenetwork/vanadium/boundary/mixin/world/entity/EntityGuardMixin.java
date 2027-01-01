package com.synsenetwork.vanadium.boundary.mixin.world.entity;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Turns move bodies of their own, and the server thread moves the entities after them. */
@Mixin(Entity.class)
public abstract class EntityGuardMixin {
    @Inject(method = "baseTick", at = @At("HEAD"))
    private void vanadium$guardTick(CallbackInfo ci) {
        WorkerBoundary.keepOut("Entity.baseTick");
    }

    @Inject(method = "setPosRaw", at = @At("HEAD"))
    private void vanadium$guardMove(CallbackInfo ci) {
        WorkerBoundary.keepOut("Entity.setPosRaw");
    }

    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void vanadium$guardRemoval(CallbackInfo ci) {
        WorkerBoundary.keepOut("Entity.setRemoved");
    }
}
