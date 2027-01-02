package com.synsenetwork.vanadium.decoration;

import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.data.worldgen.placement.OrePlacements;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;

/**
 * The ores of a generator that {@link OreAssembly} places instead of vanilla. Those are the features of vanilla's step
 * for ores whose veins are found without a look at the terrain, and the Nether's own ores of that kind, which have a
 * later step. All others stay vanilla's, such as ancient debris, which only lies where no air is next to it.
 *
 * <p>It also knows which biomes have which ore. Vanilla collects a biome's features when it is first asked, under a
 * lock, and then hashes the whole placement of an ore for each vein. Nothing here belongs to one level, so levels may
 * share a generator. Immutable.
 */
public final class OreCatalogue {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** All features of this one are considered. */
    static final int STEP = GenerationStep.Decoration.UNDERGROUND_ORES.ordinal();

    /** Of this one only {@link #laterOres}. It also has infested stone, and features that look at the terrain. */
    static final int LATER_STEP = GenerationStep.Decoration.UNDERGROUND_DECORATION.ordinal();

    private static final List<ResourceKey<PlacedFeature>> NETHER_ORES = List.of(OrePlacements.ORE_MAGMA,
            OrePlacements.ORE_SOUL_SAND, OrePlacements.ORE_GRAVEL_NETHER, OrePlacements.ORE_BLACKSTONE,
            OrePlacements.ORE_GOLD_NETHER, OrePlacements.ORE_QUARTZ_NETHER, OrePlacements.ORE_GOLD_DELTAS,
            OrePlacements.ORE_QUARTZ_DELTAS);

    static final OreCatalogue EMPTY = new OreCatalogue(List.of(), Reference2ObjectMaps.emptyMap());

    /** Hears of the veins of a chunk, in the same order each time. */
    @FunctionalInterface
    interface VeinProposals {
        /** @param origin in the chunk, at any height. Its biome may still refuse the ore. */
        void propose(BlockPos origin, long veinSeed);
    }

    /** As vanilla's {@link PlacementModifier}, but any number of threads may use it together. */
    @FunctionalInterface
    interface PlacementStep {
        void modify(PlacementContext context, RandomSource random, BlockPos pos, Consumer<BlockPos> output);
    }

    /**
     * @param step      {@link #STEP} or {@link #LATER_STEP}
     * @param index     vanilla's within the step. Both go into its random numbers and the order of the ores.
     * @param position  in {@link #ores()}. Two steps may have ores with the same index.
     * @param placement without the check of the biome, which comes last
     */
    record Ore(int step, int index, int position, PlacedFeature placed, OreFeature feature,
            List<PlacementStep> placement) {
        /**
         * Takes the origins of chunks and proposes the veins of each before it returns. One serves for all chunks of
         * an assembly, so that no vein needs a callback of its own.
         *
         * @param random seeded by the caller for this ore before each chunk
         */
        Consumer<BlockPos> veinsOf(PlacementContext context, RandomSource random, VeinProposals proposals) {
            Consumer<BlockPos> first = origin -> proposals.propose(origin, random.nextLong());
            for (int i = this.placement.size() - 1; i >= 0; i--) {
                PlacementStep step = this.placement.get(i);
                Consumer<BlockPos> next = first;
                first = pos -> step.modify(context, random, pos, next);
            }
            return first;
        }
    }

    private final List<Ore> ores;
    private final Reference2ObjectMap<PlacedFeature, Ore> oresByFeature = new Reference2ObjectOpenHashMap<>();

    /** By biome: the {@link Ore#position} of each ore that it has. */
    private final Reference2ObjectMap<Biome, BitSet> oresByBiome;

    private OreCatalogue(List<Ore> ores, Reference2ObjectMap<Biome, BitSet> oresByBiome) {
        this.ores = List.copyOf(ores);
        this.oresByBiome = oresByBiome;
        for (Ore ore : ores) {
            this.oresByFeature.put(ore.placed, ore);
        }
    }

    /** The ores to consider in {@link #LATER_STEP}. A data pack may have changed them or taken them out. */
    static ReferenceSet<PlacedFeature> laterOres(HolderGetter<PlacedFeature> features) {
        ReferenceSet<PlacedFeature> ores = new ReferenceOpenHashSet<>();
        for (ResourceKey<PlacedFeature> key : NETHER_ORES) {
            features.get(key).ifPresent(feature -> ores.add(feature.value()));
        }
        return ores;
    }

    /**
     * On the thread that decorates the level's chunks.
     *
     * @param featuresPerStep vanilla's order for this generator
     * @param laterOres       the only features of {@link #LATER_STEP} that are considered
     * @param biomes          all that a chunk can have. Blending and older saves bring some that the generator hasn't.
     * @param heights         of the level, only to warn of ranges that are empty there
     */
    static OreCatalogue of(List<FeatureSorter.StepFeatureData> featuresPerStep,
            ReferenceSet<PlacedFeature> laterOres, Iterable<Biome> biomes, WorldGenerationContext heights) {
        List<Ore> ores = new ArrayList<>();
        for (int step = STEP; step <= LATER_STEP && step < featuresPerStep.size(); step++) {
            List<PlacedFeature> features = featuresPerStep.get(step).features();
            for (int index = 0; index < features.size(); index++) {
                PlacedFeature placed = features.get(index);
                if (step == LATER_STEP && !laterOres.contains(placed)) {
                    continue;
                }
                if (isSupported(placed) && !isInAnotherStep(placed, step, featuresPerStep)) {
                    ores.add(new Ore(step, index, ores.size(), placed, (OreFeature) placed.feature().value(),
                            placementSteps(placed, heights)));
                }
            }
        }
        return ores.isEmpty() ? EMPTY : new OreCatalogue(ores, oresByBiome(ores, biomes));
    }

    private static List<PlacementStep> placementSteps(PlacedFeature placed, WorldGenerationContext heights) {
        List<PlacementStep> placement = new ArrayList<>();
        for (PlacementModifier modifier : placed.placement().subList(0, placed.placement().size() - 1)) {
            placement.add(step(modifier, heights));
        }
        return List.copyOf(placement);
    }

    private static PlacementStep step(PlacementModifier modifier, WorldGenerationContext heights) {
        if (!(modifier instanceof HeightRangePlacement range)) {
            return modifier::modify;
        }

        OreHeight height = OreHeight.of(range.height());
        if (height == null) {
            // A constant one, which vanilla finds without anything to remember.
            return modifier::modify;
        }
        if (height.isEmpty(heights)) {
            LOGGER.warn("Empty height range of an ore: {}", range.height());
        }
        return height;
    }

    /** Noise generators take the features from the biomes themselves. */
    private static Reference2ObjectMap<Biome, BitSet> oresByBiome(List<Ore> ores, Iterable<Biome> biomes) {
        Reference2ObjectMap<Biome, BitSet> oresByBiome = new Reference2ObjectOpenHashMap<>();
        for (Biome biome : biomes) {
            BiomeGenerationSettings settings = biome.getGenerationSettings();
            BitSet positions = new BitSet(ores.size());
            for (Ore ore : ores) {
                if (settings.hasFeature(ore.placed)) {
                    positions.set(ore.position);
                }
            }
            oresByBiome.put(biome, positions);
        }
        return oresByBiome;
    }

    /** Whether its veins start in the chunk, reach no further than the next one, and need nothing but the seed. */
    private static boolean isSupported(PlacedFeature placed) {
        // A subclass may place something else.
        if (placed.feature().value().getClass() != OreFeature.class
                || OreVein.reach(((OreFeature) placed.feature().value()).size()) > OreVein.MAX_REACH) {
            return false;
        }

        List<PlacementModifier> placement = placed.placement();
        if (placement.isEmpty() || !(placement.getLast() instanceof BiomeFilter)) {
            return false;
        }

        int spreads = 0;
        for (PlacementModifier modifier : placement.subList(0, placement.size() - 1)) {
            switch (modifier) {
                case InSquarePlacement square when square.getClass() == InSquarePlacement.class -> spreads++;
                case HeightRangePlacement range when isSupported(range.height()) -> {
                }
                case CountPlacement _, RarityFilter _ -> {
                }
                default -> {
                    return false;
                }
            }
        }
        return spreads <= 1;
    }

    private static boolean isSupported(HeightProvider height) {
        return height instanceof ConstantHeight || OreHeight.of(height) != null;
    }

    /** Vanilla is asked by feature alone whether to place one, so the other step would lose it. */
    private static boolean isInAnotherStep(PlacedFeature placed, int ownStep,
            List<FeatureSorter.StepFeatureData> featuresPerStep) {
        for (int step = 0; step < featuresPerStep.size(); step++) {
            if (step != ownStep && featuresPerStep.get(step).features().contains(placed)) {
                return true;
            }
        }
        return false;
    }

    /** By step, and within one by index. */
    List<Ore> ores() {
        return this.ores;
    }

    /** Whether the biome lets one of these ores start in it. Any thread. */
    boolean hasOre(Biome biome, Ore ore) {
        BitSet positions = this.oresByBiome.get(biome);
        if (positions == null) {
            throw new IllegalArgumentException("the biome is not in the registry of the server");
        }
        return positions.get(ore.position);
    }

    /** Whether vanilla must not place it in any chunk. */
    public boolean owns(PlacedFeature feature) {
        return this.oresByFeature.containsKey(feature);
    }

    /** Whether it is one of these ores and has the later step. */
    boolean isLater(PlacedFeature feature) {
        Ore ore = this.oresByFeature.get(feature);
        return ore != null && ore.step == LATER_STEP;
    }

    public boolean isEmpty() {
        return this.ores.isEmpty();
    }
}
