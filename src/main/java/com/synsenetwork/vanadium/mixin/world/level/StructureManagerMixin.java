package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tick.TickAttempt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Which structures are at a place can depend on chunks up to eight away, where they start, and those need not be
 * loaded. Vanilla waits for them. A tick finds no structure whose start is not loaded, and has it loaded for whoever
 * asks next.
 */
@Mixin(StructureManager.class)
public abstract class StructureManagerMixin {
    @WrapOperation(method = "fillStartsForStructure", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/LevelAccessor;getChunk("
                    + "IILnet/minecraft/world/level/chunk/status/ChunkStatus;)"
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private @Nullable ChunkAccess vanadium$doNotWait(LevelAccessor level, int x, int z, ChunkStatus status,
                                                     Operation<ChunkAccess> original) {
        if (!TickAttempt.isRunning()) {
            return original.call(level, x, z, status);
        }

        ParallelChunkCache chunks = (ParallelChunkCache) level.getChunkSource();
        ChunkAccess chunk = chunks.getChunk(x, z, status, false);
        if (chunk == null) {
            CurrentWave.runAfterParallelWave(() -> chunks.loadForAWhile(ChunkPos.pack(x, z), status));
        }
        return chunk;
    }

    @WrapOperation(method = "fillStartsForStructure", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/StructureManager;"
                    + "getStartForStructure(Lnet/minecraft/world/level/levelgen/structure/Structure;"
                    + "Lnet/minecraft/world/level/chunk/StructureAccess;)"
                    + "Lnet/minecraft/world/level/levelgen/structure/StructureStart;"))
    private @Nullable StructureStart vanadium$findNone(StructureManager self, Structure structure,
                                                       @Nullable StructureAccess chunk,
                                                       Operation<StructureStart> original) {
        return chunk == null ? null : original.call(self, structure, chunk);
    }
}
