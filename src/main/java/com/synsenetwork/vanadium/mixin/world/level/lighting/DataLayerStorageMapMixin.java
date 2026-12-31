package com.synsenetwork.vanadium.mixin.world.level.lighting;

import com.synsenetwork.vanadium.collections.CopyOnWriteLongObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gives the block and sky light storages a section map whose {@code clone} shares structure, so publishing the
 * visible snapshot ({@code LayerLightSectionStorage.swapSectionMap}) does not copy every section. Both
 * {@code copy()} overrides build their snapshot from {@code map.clone()}, which already returns the shared map;
 * only the storages' initial empty maps are replaced. Sky light's {@code topSections} is still cloned in full: it
 * holds one entry per column and was under 1% of the snapshot allocation.
 */
@Mixin(DataLayerStorageMap.class)
public abstract class DataLayerStorageMapMixin {
    @Shadow
    @Final
    @Mutable
    protected Long2ObjectOpenHashMap<DataLayer> map;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$installSharedSnapshots(CallbackInfo ci) {
        if (this.map instanceof CopyOnWriteLongObjectOpenHashMap) {
            return;
        }

        CopyOnWriteLongObjectOpenHashMap<DataLayer> shared = new CopyOnWriteLongObjectOpenHashMap<>();
        shared.defaultReturnValue(this.map.defaultReturnValue());
        shared.putAll(this.map);
        this.map = shared;
    }
}
