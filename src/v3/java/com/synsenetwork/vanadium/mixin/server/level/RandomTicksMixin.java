package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.randomtick.RandomTicks;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Consumer;

/**
 * Vanilla picks some positions of each section of each ticking chunk, most of them in vain, and ticks what it hits
 * before it goes on. {@link RandomTicks} only gets the chunks from here.
 */
@Mixin(ServerChunkCache.class)
public abstract class RandomTicksMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @WrapOperation(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;forEachBlockTickingChunk(Ljava/util/function/Consumer;)V"))
    private void vanadium$tickDrawnBlocks(ChunkMap chunks, Consumer<LevelChunk> tickChunk, Operation<Void> original) {
        RandomTicks ticks = RandomTicks.of(this.level);
        if (ticks == null) {
            original.call(chunks, tickChunk);
            return;
        }

        ticks.beginTick();
        Consumer<LevelChunk> visit = ticks::visit;
        original.call(chunks, visit);
        ticks.endTick();
    }
}
