package com.synsenetwork.vanadium.mixin.world.level.chunk.status;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.structure.ChunkDispatcher;
import com.synsenetwork.vanadium.structure.StructureReferences;
import com.synsenetwork.vanadium.structure.StructureStartsAccess;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Vanilla looks through the 289 chunks around each new chunk for structures that reach into it, and first lists them in
 * a region, all on the one thread that every new chunk of the level needs. Here a worker looks through the holders that
 * the step has anyway. They keep chunks with finished starts, and the step's claim on them lasts until it ends.
 */
@Mixin(ChunkStatusTasks.class)
public abstract class StructureReferencesMixin {
    @WrapMethod(method = "generateStructureReferences")
    private static CompletableFuture<ChunkAccess> vanadium$findInTurn(WorldGenContext context, ChunkStep step,
            StaticCache2D<GenerationChunkHolder> chunks, ChunkAccess chunk,
            Operation<CompletableFuture<ChunkAccess>> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        ServerLevel level = context.level();
        StructureManager structures = level.structureManager();
        StructureStartsAccess access = (StructureStartsAccess) level.getChunkSource().chunkMap;
        if (vanadium == null || !structures.shouldGenerateStructures()
                || !access.vanadium$structureStarts().areReferencesForWorker()) {
            return original.call(context, step, chunks, chunk);
        }

        ChunkPos pos = chunk.getPos();
        ChunkDispatcher dispatcher = access.vanadium$dispatcher(chunks.get(pos.x(), pos.z()));
        return vanadium.generation().supply(GenerationTurns.Step.REFERENCES,
                () -> StructureReferences.find(pos, (chunkX, chunkZ) -> Objects.requireNonNull(
                        chunks.get(chunkX, chunkZ).getChunkIfPresentUnchecked(ChunkStatus.STRUCTURE_STARTS),
                        "a chunk nearby has no structure starts").getAllStarts().values()),
                Util.backgroundExecutor().forName("findStructureReferences"))
                .thenCompose(found -> found.addTo(chunk, structures, dispatcher));
    }
}
