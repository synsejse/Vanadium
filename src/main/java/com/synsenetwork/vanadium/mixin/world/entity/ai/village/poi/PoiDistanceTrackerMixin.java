package com.synsenetwork.vanadium.mixin.world.entity.ai.village.poi;

import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Village distance levels are read by every mob's village checks; reads must not need the monitor. */
@Mixin(targets = "net.minecraft.world.entity.ai.village.poi.PoiManager$DistanceTracker")
public abstract class PoiDistanceTrackerMixin {
    @Shadow
    @Final
    @Mutable
    private Long2ByteMap levels;

    /**
     * Installed explicitly: Mixin may drop shadow-field initializers once the class adds fields of its own. The
     * constructor has already set vanilla's map's default level (7), so it carries over.
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        ConcurrentLongByteMap replacement = new ConcurrentLongByteMap();
        replacement.defaultReturnValue(this.levels.defaultReturnValue());
        this.levels = replacement;
    }
}
