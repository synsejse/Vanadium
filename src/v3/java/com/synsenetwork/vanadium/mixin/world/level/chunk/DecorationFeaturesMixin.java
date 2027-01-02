package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.decoration.OreAssembly;
import com.synsenetwork.vanadium.decoration.OreCatalogue;
import com.synsenetwork.vanadium.decoration.OreCatalogueAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Supplier;

/**
 * Vanilla's ore veins write into the chunks around the one they start in, so what is there depends on the order that
 * the chunks are decorated in. Here each chunk places its part of all veins itself, before its other features. Ores of
 * a later step, as in the Nether, wait until vanilla gets to the first of them.
 */
@Mixin(ChunkGenerator.class)
public abstract class DecorationFeaturesMixin implements OreCatalogueAccess {
    @Shadow
    @Final
    private Supplier<List<FeatureSorter.StepFeatureData>> featuresPerStep;

    /**
     * Immutable with final fields, so a plain field is enough to publish it. Two levels with the same generator may
     * both make one at first, and it is the same.
     */
    @Unique
    private @Nullable OreCatalogue vanadium$knownOres;

    @Override
    public OreCatalogue vanadium$oreCatalogue(WorldGenLevel level) {
        OreCatalogue known = this.vanadium$knownOres;
        if (known == null) {
            known = OreAssembly.catalogue((ChunkGenerator) (Object) this, this.featuresPerStep.get(), level);
            this.vanadium$knownOres = known;
        }
        return known;
    }

    @Inject(method = "applyBiomeDecoration", at = @At("HEAD"))
    private void vanadium$placeOres(WorldGenLevel level, ChunkAccess chunk, StructureManager structureManager,
            CallbackInfo callback, @Share("ores") LocalRef<@Nullable OreAssembly> ores) {
        if (VanadiumServer.instance() == null) {
            return;
        }

        OreCatalogue catalogue = this.vanadium$oreCatalogue(level);
        if (!catalogue.isEmpty()) {
            OreAssembly assembly = OreAssembly.inRegion(level, (ChunkGenerator) (Object) this, catalogue);
            assembly.placeIn(chunk);
            ores.set(assembly);
        }
    }

    @WrapOperation(method = "applyBiomeDecoration", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/placement/FeaturePlacer;placeWithBiomeCheck("
                    + "Lnet/minecraft/world/level/levelgen/placement/PlacedFeature;"
                    + "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z"))
    private boolean vanadium$placeOwnOres(FeaturePlacer placer, PlacedFeature feature, RandomSource random,
            BlockPos origin, Operation<Boolean> original, @Local(argsOnly = true) ChunkAccess chunk,
            @Share("ores") LocalRef<@Nullable OreAssembly> ores) {
        OreAssembly assembly = ores.get();
        if (assembly != null && assembly.placesInstead(feature, chunk)) {
            return false;
        }
        return original.call(placer, feature, random, origin);
    }

    /**
     * Vanilla leaves out biomes that the generator hasn't, as in an older save. If only those have ores of the later
     * step, it gets to none of them.
     */
    @Inject(method = "applyBiomeDecoration", at = @At("TAIL"))
    private void vanadium$placeRemainingOres(WorldGenLevel level, ChunkAccess chunk,
            StructureManager structureManager, CallbackInfo callback,
            @Share("ores") LocalRef<@Nullable OreAssembly> ores) {
        OreAssembly assembly = ores.get();
        if (assembly != null) {
            assembly.placeLaterIn(chunk);
        }
    }
}
