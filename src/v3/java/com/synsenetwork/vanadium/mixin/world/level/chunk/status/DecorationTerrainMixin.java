package com.synsenetwork.vanadium.mixin.world.level.chunk.status;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.decoration.OreAssembly;
import com.synsenetwork.vanadium.decoration.OreCatalogue;
import com.synsenetwork.vanadium.decoration.OreCatalogueAccess;
import com.synsenetwork.vanadium.decoration.OreLayerAccess;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Vanilla looks for the ores on the one thread that decorates all chunks of a level, after neighbours may have changed
 * the terrain. Here the job that built the terrain decides them, while the chunk is still its own.
 */
@Mixin(ChunkStatusTasks.class)
public abstract class DecorationTerrainMixin {
    @WrapOperation(method = "buildTerrain", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/ChunkGenerator;buildTerrain("
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;"
                    + "Lnet/minecraft/world/level/levelgen/blending/Blender;"
                    + "Lnet/minecraft/world/level/levelgen/RandomState;"
                    + "Lnet/minecraft/world/level/StructureManager;"
                    + "Lnet/minecraft/world/level/biome/BiomeManager;"
                    + "Lnet/minecraft/server/level/WorldGenRegion;Ljava/util/Set;)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private static CompletableFuture<ChunkAccess> vanadium$decideOres(ChunkGenerator generator, ChunkAccess chunk,
            Blender blender, RandomState randomState, StructureManager structureManager, BiomeManager biomeManager,
            WorldGenRegion region, Set<Holder<Biome>> possibleBiomes,
            Operation<CompletableFuture<ChunkAccess>> original) {
        CompletableFuture<ChunkAccess> building = original.call(generator, chunk, blender, randomState,
                structureManager, biomeManager, region, possibleBiomes);
        // Vanilla still replaces the old bedrock of a chunk that it upgrades, so that one gets its ores later.
        if (VanadiumServer.instance() == null || SharedConstants.DEBUG_DISABLE_FEATURES || chunk.isUpgrading()) {
            return building;
        }

        // Asked for here, because the workers must not fill it.
        OreCatalogue catalogue = ((OreCatalogueAccess) generator).vanadium$oreCatalogue(region);
        if (catalogue.isEmpty()) {
            return building;
        }
        return building.thenApply(terrain -> {
            ((OreLayerAccess) terrain).vanadium$setOreLayer(
                    OreAssembly.inRegion(region, generator, catalogue).assemble(terrain));
            return terrain;
        });
    }
}
