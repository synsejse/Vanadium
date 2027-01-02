package com.synsenetwork.vanadium.mixin.world.level.chunk;

import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Whether the level has the chunk, which begins before the chunk's load is complete. Server thread. */
@Mixin(LevelChunk.class)
public interface LoadedLookupAccessor {
    @Accessor("loaded")
    boolean vanadium$isLoaded();
}
