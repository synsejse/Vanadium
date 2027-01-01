package com.synsenetwork.vanadium.mixin.world.level.lighting;

import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The light of an engine, which only the light thread may change. */
@Mixin(LightEngine.class)
public interface LightEngineAccessor {
    @Accessor("storage")
    LayerLightSectionStorage<?> vanadium$storage();
}
