package com.synsenetwork.vanadium.integration.mixin.server.level;

import com.synsenetwork.vanadium.integration.HeldLoginEntities;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * How long a region file takes is up to the disk, so {@code LoginEntityChecks} decides here when a login hears that
 * the entities around it are loaded. Nothing changes while it holds none.
 */
@Mixin(ServerLevel.class)
public abstract class HeldLoginEntitiesMixin {
    @Inject(method = "areEntitiesLoaded", at = @At("RETURN"), cancellable = true)
    private void vanadium$refuseHeld(long chunk, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && HeldLoginEntities.refuses((ServerLevel) (Object) this, chunk)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "waitForEntities", at = @At("HEAD"))
    private void vanadium$guardWait(ChunkPos center, int radius, CallbackInfo ci) {
        HeldLoginEntities.guardWait((ServerLevel) (Object) this, center, radius);
    }
}
