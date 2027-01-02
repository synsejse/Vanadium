package com.synsenetwork.vanadium.mixin.world.level.biome;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The climates of a level's biomes, whether they come from a preset or not. */
@Mixin(MultiNoiseBiomeSource.class)
public interface MultiNoiseBiomeSourceInvoker {
    @Invoker("parameters")
    Climate.ParameterList<Holder<Biome>> vanadium$parameters();
}
