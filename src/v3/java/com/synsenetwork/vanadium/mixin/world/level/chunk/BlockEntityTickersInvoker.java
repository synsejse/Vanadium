package com.synsenetwork.vanadium.mixin.world.level.chunk;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Lets the level tick a block entity or not, while the chunk keeps it. Server thread. */
@Mixin(LevelChunk.class)
public interface BlockEntityTickersInvoker {
    /** With a new ticker from its block, also if it has one already. */
    @Invoker("updateBlockEntityTicker")
    void vanadium$addTicker(BlockEntity blockEntity);

    /** Until it gets one again, which every change of its block state does, too. */
    @Invoker("removeBlockEntityTicker")
    void vanadium$removeTicker(BlockPos pos);
}
