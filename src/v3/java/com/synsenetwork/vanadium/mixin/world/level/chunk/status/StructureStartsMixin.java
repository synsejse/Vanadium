package com.synsenetwork.vanadium.mixin.world.level.chunk.status;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.structure.StartCreation;
import com.synsenetwork.vanadium.structure.StructureStartsAccess;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

/**
 * Vanilla creates the structures of a level one after the other, on the one thread that all its new chunks need. Here
 * a worker creates those of a chunk, or one of Minecraft's background threads once the turns are closed. The level
 * hears of them on vanilla's thread, and the step ends there.
 */
@Mixin(ChunkStatusTasks.class)
public abstract class StructureStartsMixin {
    /** The arguments have been read from the level already. */
    @WrapOperation(method = "generateStructureStarts", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/ChunkGenerator;createStructures("
                    + "Lnet/minecraft/core/RegistryAccess;"
                    + "Lnet/minecraft/world/level/chunk/ChunkGeneratorStructureState;"
                    + "Lnet/minecraft/world/level/StructureManager;"
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;"
                    + "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;"
                    + "Lnet/minecraft/resources/ResourceKey;)V"))
    private static void vanadium$createInTurn(ChunkGenerator generator, RegistryAccess registries,
            ChunkGeneratorStructureState state, StructureManager structureManager, ChunkAccess chunk,
            StructureTemplateManager templates, ResourceKey<Level> dimension, Operation<Void> original,
            @Local(argsOnly = true) WorldGenContext context,
            @Local(argsOnly = true) StaticCache2D<GenerationChunkHolder> chunks,
            @Share("creation") LocalRef<@Nullable StartCreation> creation) {
        VanadiumServer vanadium = VanadiumServer.instance();
        ChunkPos pos = chunk.getPos();
        StructureStartsAccess access = (StructureStartsAccess) context.level().getChunkSource().chunkMap;
        if (vanadium == null || !access.vanadium$structureStarts().areForWorker(pos)) {
            original.call(generator, registries, state, structureManager, chunk, templates, dimension);
            return;
        }

        creation.set(StartCreation.begin(
                () -> original.call(generator, registries, state, structureManager, chunk, templates, dimension),
                vanadium.generation().executor(GenerationTurns.Step.STRUCTURES,
                        Util.backgroundExecutor().forName("createStructures")),
                access.vanadium$dispatcher(chunks.get(pos.x(), pos.z()))));
    }

    @WrapOperation(method = "generateStructureStarts", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;onStructureStartsAvailable("
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;)V"))
    private static void vanadium$announceCreated(ServerLevel level, ChunkAccess chunk, Operation<Void> original,
            @Share("creation") LocalRef<@Nullable StartCreation> creation) {
        StartCreation running = creation.get();
        if (running == null) {
            original.call(level, chunk);
        } else {
            running.then(() -> original.call(level, chunk));
        }
    }

    @ModifyReturnValue(method = "generateStructureStarts", at = @At("RETURN"))
    private static CompletableFuture<ChunkAccess> vanadium$awaitCreation(CompletableFuture<ChunkAccess> step,
            @Share("creation") LocalRef<@Nullable StartCreation> creation) {
        StartCreation running = creation.get();
        return running == null ? step : running.finish(step);
    }
}
