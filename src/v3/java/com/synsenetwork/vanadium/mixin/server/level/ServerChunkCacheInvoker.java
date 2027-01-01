package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Applies changed tickets, as vanilla does before it saves the chunks. Server thread. */
@Mixin(ServerChunkCache.class)
public interface ServerChunkCacheInvoker {
    @Invoker("runDistanceManagerUpdates")
    boolean vanadium$runDistanceManagerUpdates();
}
