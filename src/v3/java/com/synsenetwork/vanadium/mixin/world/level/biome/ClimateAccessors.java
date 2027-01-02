package com.synsenetwork.vanadium.mixin.world.level.biome;

import net.minecraft.world.level.biome.Climate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Only a place for the accessor in it: {@code Climate.RTree} is protected, and can be named nowhere but in a subclass
 * of {@link Climate}. Never loaded itself.
 */
public abstract class ClimateAccessors extends Climate {
    private ClimateAccessors() {
    }

    /** The tree that a list of climates is searched with. It is a {@code BiomeHintAccess}. */
    @Mixin(Climate.ParameterList.class)
    public interface ListAccessor {
        @Accessor("index")
        Climate.RTree<?> vanadium$tree();
    }
}
