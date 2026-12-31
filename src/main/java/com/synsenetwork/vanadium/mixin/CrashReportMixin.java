package com.synsenetwork.vanadium.mixin;

import com.synsenetwork.vanadium.tick.NotLoadedException;
import net.minecraft.CrashReport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Whoever reports a crash caught everything, also what only ends an attempt. */
@Mixin(CrashReport.class)
public abstract class CrashReportMixin {
    @Inject(method = "forThrowable", at = @At("HEAD"))
    private static void vanadium$endAttempt(Throwable cause, String title, CallbackInfoReturnable<CrashReport> cir) {
        if (cause instanceof NotLoadedException missing) {
            throw missing;
        }
    }
}
