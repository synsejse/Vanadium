package com.synsenetwork.vanadium.mixin.world.entity.ai.village.poi;

import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import com.synsenetwork.vanadium.concurrent.PoiDistanceAccess;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import net.minecraft.server.level.SectionTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Village distance levels are read by every mob's village checks; reads must not need the monitor. */
@Mixin(targets = "net.minecraft.world.entity.ai.village.poi.PoiManager$DistanceTracker")
public abstract class PoiDistanceTrackerMixin extends SectionTracker implements PoiDistanceAccess {
    @Shadow
    @Final
    @Mutable
    private Long2ByteMap levels;

    protected PoiDistanceTrackerMixin(int levelCount, int minQueueSize, int minMapSize) {
        super(levelCount, minQueueSize, minMapSize);
    }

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

    @Override
    public boolean vanadium$hasPendingUpdates() {
        return this.hasWork();
    }

    @Override
    public int vanadium$storedLevel(long sectionPos) {
        return this.levels.get(sectionPos);
    }

    @Override
    public int vanadium$levelFromSource(long sectionPos) {
        return this.getLevelFromSource(sectionPos);
    }
}
