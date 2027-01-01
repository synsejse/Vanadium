package com.synsenetwork.vanadium.mixin.world.level.levelgen;

import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.function.Supplier;

/** The sea and the lava of a generator, which vanilla makes the first time that somebody asks. */
@Mixin(NoiseBasedChunkGenerator.class)
public interface TerrainFluidsAccessor {
    @Accessor("globalFluidPicker")
    Supplier<Aquifer.FluidPicker> vanadium$fluids();
}
