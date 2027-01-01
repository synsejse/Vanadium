package com.synsenetwork.vanadium.mixin.world.level.levelgen;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Vanilla builds the terrain of new chunks on as many threads as there are processors, beside the simulation's. It
 * also locks a section for every block of the surface and the caves, where the job has the chunk to itself.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin {
    @WrapOperation(method = "buildTerrain", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;"
                    + "Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkAccess> vanadium$buildTerrainInTurns(Supplier<ChunkAccess> kernel,
            Executor minecraft, Operation<CompletableFuture<ChunkAccess>> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium == null ? original.call(kernel, minecraft)
                : vanadium.generation().supply(GenerationTurns.Step.TERRAIN, kernel, minecraft);
    }

    @WrapMethod(method = "buildSurface")
    private void vanadium$ownSurface(ChunkAccess chunk, NoiseChunk noiseChunk, RandomState randomState,
            BiomeManager biomeManager, Set<Holder<Biome>> possibleBiomes, MaterialRule materialRule,
            Operation<Void> original) {
        try (TerrainWrites _ = TerrainWrites.begin(chunk)) {
            original.call(chunk, noiseChunk, randomState, biomeManager, possibleBiomes, materialRule);
        }
    }

    @WrapMethod(method = "generateCarvers")
    private void vanadium$ownCarvers(ChunkAccess chunk, Blender blender, NoiseChunk noiseChunk,
            RandomState randomState, BiomeManager biomeManager, @Nullable WorldGenRegion carverBiomeRegion,
            MaterialRule materialRule, Operation<Void> original) {
        try (TerrainWrites _ = TerrainWrites.begin(chunk)) {
            original.call(chunk, blender, noiseChunk, randomState, biomeManager, carverBiomeRegion, materialRule);
        }
    }
}
