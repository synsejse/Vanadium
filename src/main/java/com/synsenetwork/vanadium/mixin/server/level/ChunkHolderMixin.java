package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Block changes and light updates reach a chunk from any worker. Vanilla's local and stored references to a section's
 * set stay identical, and the holder's monitor protects creating, filling and clearing the sets together with the
 * broadcast flags.
 */
@Mixin(ChunkHolder.class)
public abstract class ChunkHolderMixin {
    @WrapMethod(method = "blockChanged")
    private synchronized boolean vanadium$blockChanged(BlockPos pos, Operation<Boolean> original) {
        return original.call(pos);
    }

    @WrapMethod(method = "sectionLightChanged")
    private synchronized boolean vanadium$sectionLightChanged(LightLayer layer, int sectionY,
                                                              Operation<Boolean> original) {
        return original.call(layer, sectionY);
    }

    @WrapMethod(method = "hasChangesToBroadcast")
    private synchronized boolean vanadium$hasChangesToBroadcast(Operation<Boolean> original) {
        return original.call();
    }

    @WrapMethod(method = "broadcastChanges")
    private synchronized void vanadium$broadcastChanges(LevelChunk chunk, Operation<Void> original) {
        original.call(chunk);
    }
}
