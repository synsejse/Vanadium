package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The one thread on which Minecraft runs the steps of a level's new chunks, for structures of mods. Any thread. */
@Mixin(ChunkMap.class)
public interface WorldgenDispatcherAccessor {
    @Accessor("worldgenTaskDispatcher")
    ChunkTaskDispatcher vanadium$worldgenDispatcher();
}
