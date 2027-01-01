package com.synsenetwork.vanadium.mixin.world.level.lighting;

import com.synsenetwork.vanadium.light.LightStorageAccess;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Takes the light of a whole section at once, where vanilla only sets single blocks. */
@Mixin(LayerLightSectionStorage.class)
public abstract class LayerLightSectionStorageMixin implements LightStorageAccess {
    @Shadow
    @Final
    protected DataLayerStorageMap<?> updatingSectionData;

    /** What the next batch publishes. */
    @Shadow
    @Final
    protected LongSet changedSections;

    /** What the next batch tells the chunks of, which are then saved and sent. */
    @Shadow
    @Final
    protected LongSet sectionsAffectedByLightUpdates;

    @Override
    public @Nullable DataLayer vanadium$light(long section) {
        return this.updatingSectionData.getLayer(section);
    }

    @Override
    public void vanadium$setLight(long section, DataLayer light) {
        this.updatingSectionData.setLayer(section, light);
        this.updatingSectionData.clearCache();
        this.changedSections.add(section);
        this.sectionsAffectedByLightUpdates.add(section);
    }
}
