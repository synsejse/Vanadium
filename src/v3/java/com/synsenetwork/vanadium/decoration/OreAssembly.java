package com.synsenetwork.vanadium.decoration;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Gives a new chunk all of its ores, also those of veins that start in the chunks around it. The veins are proposed
 * from the seed and the biomes alone, and each chunk decides about its own blocks from its own terrain. So it makes no
 * difference which of two chunks comes first, and no chunk writes to another one.
 *
 * <p>The ores are applied in vanilla's order, by step and then by index, and the veins of one ore by the chunk that
 * they start in, from west to east and then from north to south. Any thread, one object per thread.
 */
public final class OreAssembly {
    private static final int CHUNKS_AROUND = 3 * 3;

    /**
     * Biomes of the nine chunks being decorated, in quart coordinates. This reads the region itself and must never
     * serve as the detached biome resolver of a background search. The terrain checks also supply a reference source.
     */
    @FunctionalInterface
    public interface RegionBiomes {
        Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ);
    }

    private final WorldGenLevel level;
    private final ChunkGenerator generator;
    private final OreCatalogue catalogue;
    private final RegionBiomes biomes;

    /** @param biomes of the chunk and its neighbours, in quarts */
    public OreAssembly(WorldGenLevel level, ChunkGenerator generator, OreCatalogue catalogue, RegionBiomes biomes) {
        this.level = level;
        this.generator = generator;
        this.catalogue = catalogue;
        this.biomes = biomes;
    }

    /** With the biomes of the chunks themselves, which the region has to have around the chunk that is generated. */
    public static OreAssembly inRegion(WorldGenLevel region, ChunkGenerator generator, OreCatalogue catalogue) {
        return new OreAssembly(region, generator, catalogue, (x, y, z) ->
                region.getChunk(QuartPos.toSection(x), QuartPos.toSection(z)).getNoiseBiome(x, y, z));
    }

    /**
     * On the thread that decorates the level's chunks.
     *
     * @param featuresPerStep vanilla's order for this generator
     */
    public static OreCatalogue catalogue(ChunkGenerator generator, List<FeatureSorter.StepFeatureData> featuresPerStep,
            WorldGenLevel level) {
        // Another one may not decorate its chunks at all, as the debug world.
        if (generator.getClass() != NoiseBasedChunkGenerator.class) {
            return OreCatalogue.EMPTY;
        }
        return OreCatalogue.of(featuresPerStep,
                OreCatalogue.laterOres(level.registryAccess().lookupOrThrow(Registries.PLACED_FEATURE)),
                level.registryAccess().lookupOrThrow(Registries.BIOME), new WorldGenerationContext(generator, level));
    }

    /** Only reads the chunk, whose terrain has to be finished. */
    public OreLayer assemble(ChunkAccess chunk) {
        OreDraft draft = OreDraft.of(chunk);
        PlacementContext context = new PlacementContext(this.level, this.generator, Optional.empty());
        OreRandom random = new OreRandom(this.level.getSeed());

        BlockPos[] origins = new BlockPos[CHUNKS_AROUND];
        long[] seeds = new long[CHUNKS_AROUND];
        ChunkPos pos = chunk.getPos();
        int count = 0;
        for (int x = pos.x() - 1; x <= pos.x() + 1; x++) {
            for (int z = pos.z() - 1; z <= pos.z() + 1; z++) {
                BlockPos origin = new ChunkPos(x, z).getBlockAt(0, this.level.getMinY(), 0);
                origins[count] = origin;
                seeds[count] = random.decorationSeed(origin.getX(), origin.getZ());
                count++;
            }
        }

        for (OreCatalogue.Ore ore : this.catalogue.ores()) {
            if (ore.step() == OreCatalogue.LATER_STEP) {
                draft.startLaterStep();
            }

            OreFeature feature = ore.feature();
            Consumer<BlockPos> chunks = ore.veinsOf(context, random, (origin, veinSeed) -> {
                if (draft.isReached(origin, feature.size()) && this.hasOre(origin, ore)) {
                    draft.place(feature, new OreVein(origin, feature.size(), veinSeed));
                }
            });
            for (int i = 0; i < CHUNKS_AROUND; i++) {
                random.setFeatureSeed(seeds[i], ore.index(), ore.step());
                chunks.accept(origins[i]);
            }
        }
        return draft.finish();
    }

    /**
     * Vanilla blurs the borders between biomes by up to a quart, which would take biomes from two chunks away. Those
     * aren't there yet when the terrain is done.
     */
    private boolean hasOre(BlockPos origin, OreCatalogue.Ore ore) {
        int y = Mth.clamp(origin.getY(), this.level.getMinY(), this.level.getMaxY());
        Holder<Biome> biome = this.biomes.getNoiseBiome(QuartPos.fromBlock(origin.getX()), QuartPos.fromBlock(y),
                QuartPos.fromBlock(origin.getZ()));
        return this.catalogue.hasOre(biome.value(), ore);
    }

    /**
     * Places the ores before all other features of the chunk, except those of the later step, which stay in its layer.
     * One that was saved after its terrain, by vanilla or by us, has no layer and gets one here. On the thread that
     * decorates the chunk.
     */
    public void placeIn(ChunkAccess chunk) {
        OreLayerAccess access = (OreLayerAccess) chunk;
        OreLayer decided = access.vanadium$oreLayer();
        OreLayer layer = decided == null ? this.assemble(chunk) : decided;
        access.vanadium$setOreLayer(layer.hasLaterOres() ? layer : null);
        layer.placeIn(chunk.getSections());
    }

    /**
     * Places the ores that {@link #placeIn} has left, or nothing if there are none any more. Vanilla's basalt and
     * blackstone blobs, fortresses and others have changed the chunk by then, and what they put there stays. On the
     * thread that decorates the chunk.
     */
    public void placeLaterIn(ChunkAccess chunk) {
        OreLayerAccess access = (OreLayerAccess) chunk;
        OreLayer layer = access.vanadium$oreLayer();
        if (layer == null) {
            return;
        }
        access.vanadium$setOreLayer(null);
        layer.placeLaterIn(chunk.getSections());
    }

    /**
     * For each feature, when vanilla gets to it. The first ore of the later step brings all ores of that step.
     *
     * @return whether vanilla must not place it
     */
    public boolean placesInstead(PlacedFeature feature, ChunkAccess chunk) {
        if (this.catalogue.isLater(feature)) {
            this.placeLaterIn(chunk);
        }
        return this.catalogue.owns(feature);
    }
}
