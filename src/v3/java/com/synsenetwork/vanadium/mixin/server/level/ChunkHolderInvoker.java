package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.ChunkHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.concurrent.CompletableFuture;

/** Puts off the last save of a chunk, and with it the unload, without anybody waiting. Server thread. */
@Mixin(ChunkHolder.class)
public interface ChunkHolderInvoker {
    @Invoker("addSaveDependency")
    void vanadium$addSaveDependency(CompletableFuture<?> sync);
}
