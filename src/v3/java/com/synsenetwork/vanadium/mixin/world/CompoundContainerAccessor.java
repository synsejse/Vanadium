package com.synsenetwork.vanadium.mixin.world;

import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The halves of a double chest, in the order of their slots. Another menu may show only one of them. */
@Mixin(CompoundContainer.class)
public interface CompoundContainerAccessor {
    @Accessor("container1")
    Container vanadium$first();

    @Accessor("container2")
    Container vanadium$second();
}
