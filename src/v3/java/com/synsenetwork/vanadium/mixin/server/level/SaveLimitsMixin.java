package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.save.SaveLimits;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla goes on without what it could not save. Here the server stops before too much of it is only in memory. */
@Mixin(ServerLevel.class)
public abstract class SaveLimitsMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$watchSaveLimits(CallbackInfo ci) {
        SaveLimits.watch((ServerLevel) (Object) this);
    }
}
