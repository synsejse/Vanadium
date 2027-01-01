package com.synsenetwork.vanadium.mixin.world.level.levelgen.blending;

import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** How far from a new chunk {@link Blender#of} looks for old ones. Any thread. */
@Mixin(Blender.class)
public interface BlendingRangeAccessor {
    /** In chunks, in each direction. */
    @Accessor("HEIGHT_BLENDING_RANGE_CHUNKS")
    static int vanadium$range() {
        throw new AssertionError("the mixin is not applied");
    }
}
