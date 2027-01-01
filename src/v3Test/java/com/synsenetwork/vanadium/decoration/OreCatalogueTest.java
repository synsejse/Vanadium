package com.synsenetwork.vanadium.decoration;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.data.worldgen.placement.OrePlacements;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ClampedNormalInt;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.ScatteredOreFeature;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Except for vanilla's own ores all heights are absolute, so no placement asks for the level, and there is none. */
final class OreCatalogueTest {
    private static final int MIN_Y = -40;
    private static final int MAX_Y = 24;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final PlacementModifier HEIGHT =
            HeightRangePlacement.uniform(VerticalAnchor.absolute(MIN_Y), VerticalAnchor.absolute(MAX_Y));

    private record Vein(BlockPos origin, long seed) {
    }

    private static Feature ore() {
        return new OreFeature(new BlockMatchTest(Blocks.STONE), Blocks.IRON_ORE.defaultBlockState(), 9);
    }

    private static PlacedFeature placed(Feature feature, PlacementModifier... placement) {
        return new PlacedFeature(Holder.direct(feature), List.of(placement));
    }

    private static PlacedFeature ordinaryOre(int count) {
        return placed(ore(), CountPlacement.of(count), InSquarePlacement.spread(), HEIGHT, BiomeFilter.biome());
    }

    private static Biome biome(PlacedFeature... ores) {
        BiomeGenerationSettings.PlainBuilder settings = new BiomeGenerationSettings.PlainBuilder();
        for (PlacedFeature ore : ores) {
            settings.addFeature(OreCatalogue.STEP, Holder.direct(ore));
        }
        return new Biome.BiomeBuilder().temperature(0.5F).downfall(0.5F)
                .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0).build())
                .generationSettings(settings.build()).build();
    }

    /** With these in the step for ores and one in the step after it. */
    private static OreCatalogue catalogue(PlacedFeature later, PlacedFeature... features) {
        return catalogue(List.of(), later, features);
    }

    private static OreCatalogue catalogue(List<Biome> biomes, PlacedFeature later, PlacedFeature... features) {
        List<FeatureSorter.StepFeatureData> steps = new ArrayList<>();
        for (int step = 0; step < OreCatalogue.STEP; step++) {
            steps.add(step(List.of()));
        }
        steps.add(step(List.of(features)));
        steps.add(step(List.of(later)));
        return OreCatalogue.of(steps, biomes, null);
    }

    private static FeatureSorter.StepFeatureData step(List<PlacedFeature> features) {
        return new FeatureSorter.StepFeatureData(features, features::indexOf);
    }

    private static List<Vein> veins(OreCatalogue.Ore ore, long seed, BlockPos chunkOrigin) {
        List<Vein> veins = new ArrayList<>();
        ore.veinsOf(null, new SingleThreadedRandomSource(seed),
                (origin, veinSeed) -> veins.add(new Vein(origin, veinSeed))).accept(chunkOrigin);
        return veins;
    }

    /** An ore keeps vanilla's index, so those that stay vanilla's don't shift its random numbers. */
    @Test
    void takesOrdinaryOresAndLeavesTheRest() {
        PlacedFeature rare = placed(ore(), RarityFilter.onAverageOnceEvery(6), InSquarePlacement.spread(),
                HeightRangePlacement.triangle(VerticalAnchor.absolute(0), VerticalAnchor.absolute(9)),
                BiomeFilter.biome());
        PlacedFeature scattered = placed(new ScatteredOreFeature(new BlockMatchTest(Blocks.STONE),
                Blocks.IRON_ORE.defaultBlockState(), 9, 0.0F), InSquarePlacement.spread(), HEIGHT, BiomeFilter.biome());
        PlacedFeature everywhere = placed(ore(), InSquarePlacement.spread(), HEIGHT);
        PlacedFeature spreadTwice = placed(ore(), InSquarePlacement.spread(), InSquarePlacement.spread(), HEIGHT,
                BiomeFilter.biome());
        PlacedFeature filteredFirst = placed(ore(), BiomeFilter.biome(), InSquarePlacement.spread(), HEIGHT,
                BiomeFilter.biome());
        PlacedFeature withoutPlacement = placed(ore());
        PlacedFeature ordinary = ordinaryOre(3);
        PlacedFeature later = ordinaryOre(4);

        OreCatalogue catalogue = catalogue(later, scattered, rare, everywhere, spreadTwice, filteredFirst,
                withoutPlacement, ordinary);
        assertEquals(List.of(1, 6), catalogue.ores().stream().map(OreCatalogue.Ore::index).toList());
        assertTrue(catalogue.owns(rare));
        assertTrue(catalogue.owns(ordinary));
        for (PlacedFeature vanillas : List.of(scattered, everywhere, spreadTwice, filteredFirst, withoutPlacement,
                later)) {
            assertFalse(catalogue.owns(vanillas));
        }
    }

    @Test
    void anOreOfTwoStepsStaysVanillas() {
        PlacedFeature both = ordinaryOre(3);
        assertTrue(catalogue(both, both).isEmpty());
    }

    @Test
    void aGeneratorWithoutTheStepHasNoOres() {
        assertTrue(OreCatalogue.of(List.of(), List.of(), null).isEmpty());
    }

    /** Vanilla compares features by what is in them, so a biome has an ore that equals one of its own, too. */
    @Test
    void aBiomeHasTheOresThatVanillaFindsInIt() {
        Feature iron = ore();
        PlacedFeature first = placed(iron, InSquarePlacement.spread(), HEIGHT, BiomeFilter.biome());
        PlacedFeature equal = placed(iron, InSquarePlacement.spread(), HEIGHT, BiomeFilter.biome());
        PlacedFeature other = ordinaryOre(3);
        Biome withFirst = biome(first);
        Biome withOther = biome(other);
        Biome empty = biome();

        OreCatalogue catalogue = catalogue(List.of(withFirst, withOther, empty), ordinaryOre(1), first, equal, other);
        assertEquals(List.of(true, true, false), oresOf(catalogue, withFirst));
        assertEquals(List.of(false, false, true), oresOf(catalogue, withOther));
        assertEquals(List.of(false, false, false), oresOf(catalogue, empty));
        assertThrows(IllegalArgumentException.class, () -> oresOf(catalogue, biome(first)));
    }

    /** Whether the biome has each ore, in their order. */
    private static List<Boolean> oresOf(OreCatalogue catalogue, Biome biome) {
        return catalogue.ores().stream().map(ore -> catalogue.hasOre(biome, ore)).toList();
    }

    /** On the Overworld's own ores, and also for biomes that only other levels have. */
    @Test
    void theOverworldsBiomesKeepTheirOres() {
        HolderLookup.Provider registries = VanillaRegistries.createWorldLookup();
        List<Biome> biomes = registries.lookupOrThrow(Registries.BIOME).listElements().map(Holder::value).toList();
        MultiNoiseBiomeSource source = MultiNoiseBiomeSource.createFromPreset(
                registries.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                        .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
        List<FeatureSorter.StepFeatureData> featuresPerStep = FeatureSorter.buildFeaturesPerStep(
                List.copyOf(source.possibleBiomes()), biome -> biome.value().getGenerationSettings().features(), true);
        WorldGenerationContext heights = OreHeightTest.overworldHeights(registries, -64, 384);
        OreCatalogue catalogue = OreCatalogue.of(featuresPerStep, biomes, heights);

        assertTrue(source.possibleBiomes().size() < biomes.size(), "no biome is from another level");
        for (ResourceKey<PlacedFeature> key : List.of(OrePlacements.ORE_DIRT, OrePlacements.ORE_IRON_UPPER,
                OrePlacements.ORE_DIAMOND, OrePlacements.ORE_EMERALD)) {
            assertTrue(catalogue.owns(placed(registries, key)), () -> "vanilla places " + key.identifier());
        }
        assertFalse(catalogue.owns(placed(registries, OrePlacements.ORE_INFESTED)));

        int present = 0;
        int missing = 0;
        for (Biome biome : biomes) {
            for (OreCatalogue.Ore ore : catalogue.ores()) {
                boolean expected = biome.getGenerationSettings().hasFeature(ore.placed());
                assertEquals(expected, catalogue.hasOre(biome, ore), () -> "ore " + ore.index());
                present += expected ? 1 : 0;
                missing += expected ? 0 : 1;
            }
        }
        assertTrue(present > 0 && missing > 0);
    }

    private static PlacedFeature placed(HolderLookup.Provider registries, ResourceKey<PlacedFeature> key) {
        return registries.lookupOrThrow(Registries.PLACED_FEATURE).getOrThrow(key).value();
    }

    /** Also left and below of zero. Otherwise a chunk would have to look for veins further away. */
    @Test
    void veinsStartInTheirChunk() {
        OreCatalogue.Ore ore = catalogue(ordinaryOre(1), ordinaryOre(500)).ores().getFirst();
        BlockPos chunkOrigin = new BlockPos(-16, -64, -4096);
        List<Vein> veins = veins(ore, 5, chunkOrigin);
        assertEquals(500, veins.size());

        Set<Integer> columns = new HashSet<>();
        for (Vein vein : veins) {
            BlockPos offset = vein.origin.subtract(chunkOrigin);
            assertTrue(offset.getX() >= 0 && offset.getX() < 16 && offset.getZ() >= 0 && offset.getZ() < 16);
            assertTrue(vein.origin.getY() >= MIN_Y && vein.origin.getY() <= MAX_Y);
            columns.add(offset.getX());
        }
        assertEquals(16, columns.size());
    }

    /**
     * With one {@link OreRandom} and one callback for all chunks, as an assembly has them, against a new random of
     * vanilla's for each chunk. In both orders, because the chunks around a vein come to it after different ones.
     */
    @Test
    void chunksGetVanillasVeinsInAnyOrder() {
        PlacementModifier triangle =
                HeightRangePlacement.triangle(VerticalAnchor.absolute(MIN_Y), VerticalAnchor.absolute(MAX_Y));
        PlacedFeature uniform = placed(ore(), CountPlacement.of(UniformInt.of(1, 30)), InSquarePlacement.spread(),
                HEIGHT, BiomeFilter.biome());
        // One gaussian per chunk leaves the second of its pair behind.
        PlacedFeature gaussian = placed(ore(), CountPlacement.of(ClampedNormalInt.of(40.0F, 15.0F, 0, 90)),
                InSquarePlacement.spread(), triangle, BiomeFilter.biome());
        PlacedFeature rare = placed(ore(), RarityFilter.onAverageOnceEvery(2), InSquarePlacement.spread(), triangle,
                BiomeFilter.biome());

        List<BlockPos> chunks = new ArrayList<>();
        for (int x : new int[] {-29_999_984, -16, 0, 16, 29_999_968}) {
            for (int z : new int[] {-29_999_984, -16, 0, 16, 29_999_968}) {
                chunks.add(new BlockPos(x, -64, z));
            }
        }
        for (OreCatalogue.Ore ore : catalogue(ordinaryOre(1), uniform, gaussian, rare).ores()) {
            for (long worldSeed : new long[] {0, -1, 4_962_768_465_676_381_896L}) {
                assertVeinsAreVanillas(ore, worldSeed, chunks);
                assertVeinsAreVanillas(ore, worldSeed, chunks.reversed());
            }
        }
    }

    private static void assertVeinsAreVanillas(OreCatalogue.Ore ore, long worldSeed, List<BlockPos> chunks) {
        List<PlacementModifier> placement = ore.placed().placement();
        OreRandom random = new OreRandom(worldSeed);
        List<Vein> actual = new ArrayList<>();
        Consumer<BlockPos> veins = ore.veinsOf(null, random,
                (origin, veinSeed) -> actual.add(new Vein(origin, veinSeed)));

        int count = 0;
        for (BlockPos chunk : chunks) {
            WorldgenRandom vanillas = new WorldgenRandom(new XoroshiroRandomSource(0));
            vanillas.setFeatureSeed(vanillas.setDecorationSeed(worldSeed, chunk.getX(), chunk.getZ()), ore.index(),
                    OreCatalogue.STEP);
            List<Vein> expected = new ArrayList<>();
            addVanillasVeins(placement.subList(0, placement.size() - 1), vanillas, chunk, expected);

            actual.clear();
            random.setFeatureSeed(random.decorationSeed(chunk.getX(), chunk.getZ()), ore.index(), OreCatalogue.STEP);
            veins.accept(chunk);
            assertEquals(expected, actual, () -> "ore " + ore.index() + " in the chunk at " + chunk);
            count += expected.size();
        }
        assertTrue(count > 0, "there are no veins to compare");
    }

    private static void addVanillasVeins(List<PlacementModifier> placement, RandomSource random, BlockPos pos,
            List<Vein> veins) {
        if (placement.isEmpty()) {
            veins.add(new Vein(pos, random.nextLong()));
            return;
        }
        placement.getFirst().modify(null, random, pos,
                next -> addVanillasVeins(placement.subList(1, placement.size()), random, next, veins));
    }

    /** Each chunk around a vein proposes it again. */
    @Test
    void theSameSeedProposesTheSameVeins() {
        PlacedFeature placed = placed(ore(), CountPlacement.of(UniformInt.of(5, 50)), InSquarePlacement.spread(),
                HEIGHT, BiomeFilter.biome());
        OreCatalogue.Ore ore = catalogue(ordinaryOre(1), placed).ores().getFirst();
        List<Vein> veins = veins(ore, 9, new BlockPos(-16, -64, 0));
        assertEquals(veins, veins(ore, 9, new BlockPos(-16, -64, 0)));
        assertNotEquals(veins, veins(ore, 10, new BlockPos(-16, -64, 0)));
        assertEquals(veins.size(), veins.stream().map(Vein::seed).distinct().count());
    }
}
