package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Against Minecraft's own search, in Minecraft's own dimensions and without a level. */
final class BiomeScanTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final HolderLookup.Provider REGISTRIES = VanillaRegistries.createWorldLookup();
    private static final HolderGetter<Biome> BIOMES = REGISTRIES.lookupOrThrow(Registries.BIOME);
    private static final long SEED = -7_283_411L;

    /** A small one for searches that end without a result, in blocks. */
    private static final int SMALL_RADIUS = 400;

    /** Of a slice. The middle one ends within a column. */
    private static final List<Integer> SLICES = List.of(1, 7, BiomeSearch.SAMPLES_PER_TURN);

    /** Vanilla asks the level for nothing but its height. */
    private record Dimension(BiomeSource source, RandomState randomState, int minY, int maxY) {
        private LevelReader level() {
            return (LevelReader) Proxy.newProxyInstance(BiomeScanTest.class.getClassLoader(),
                    new Class<?>[]{LevelReader.class}, (_, method, _) -> switch (method.getName()) {
                        case "getMinY" -> this.minY;
                        case "getMaxY" -> this.maxY;
                        default -> throw new AssertionError("vanilla asks the level for " + method);
                    });
        }

        /** One of the source's own, which are compared by identity. */
        private Holder<Biome> biome(ResourceKey<Biome> key) {
            return this.source.possibleBiomes().stream().filter(biome -> biome.is(key)).findAny().orElseThrow();
        }

        private @Nullable Pair<BlockPos, Holder<Biome>> vanilla(BlockPos origin, Holder<Biome> wanted, int radius) {
            return this.source.findClosestBiome3d(origin, radius, 32, 64, wanted::equals, this.randomState,
                    this.level());
        }

        private BiomeScan scan(BlockPos origin, Holder<Biome> wanted, int radius) {
            return new BiomeScan(this.source.createCachingResolver(this.randomState), Set.of(wanted), origin,
                    this.minY, this.maxY, radius);
        }
    }

    private static Dimension dimension(BiomeSource source, ResourceKey<NoiseGeneratorSettings> settings, int minY,
                                       int maxY) {
        RandomState randomState = RandomState.create(REGISTRIES.lookupOrThrow(Registries.NOISE), SEED,
                REGISTRIES.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(settings).value());
        return new Dimension(source, randomState, minY, maxY);
    }

    private static BiomeSource preset(ResourceKey<MultiNoiseBiomeSourceParameterList> key) {
        return MultiNoiseBiomeSource.createFromPreset(
                REGISTRIES.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST).getOrThrow(key));
    }

    private static Dimension end() {
        return dimension(TheEndBiomeSource.create(BIOMES), NoiseGeneratorSettings.END, 0, 255);
    }

    private static @Nullable Pair<BlockPos, Holder<Biome>> finish(BiomeScan scan, int samples) {
        while (!scan.advance(samples)) {
            assertNull(scan.found(), "a scan goes on after it has found something");
        }
        return scan.found();
    }

    private static void assertFindsWhatVanillaFinds(Dimension dimension, BlockPos origin,
                                                    ResourceKey<Biome> biome, int radius) {
        Holder<Biome> wanted = dimension.biome(biome);
        Pair<BlockPos, Holder<Biome>> expected = dimension.vanilla(origin, wanted, radius);
        for (int samples : SLICES) {
            assertEquals(expected, finish(dimension.scan(origin, wanted, radius), samples),
                    () -> biome.identifier() + " around " + origin + ", " + samples + " places at a time");
        }
    }

    @Test
    void findsTheBiomesOfTheNether() {
        Dimension nether = dimension(preset(MultiNoiseBiomeSourceParameterLists.NETHER), NoiseGeneratorSettings.NETHER,
                0, 255);
        for (ResourceKey<Biome> biome : List.of(Biomes.SOUL_SAND_VALLEY, Biomes.CRIMSON_FOREST, Biomes.WARPED_FOREST,
                Biomes.BASALT_DELTAS, Biomes.NETHER_WASTES)) {
            assertFindsWhatVanillaFinds(nether, new BlockPos(-4321, 40, 987), biome, BiomeScan.RADIUS);
        }
    }

    /** Above and below the level, where vanilla begins at its edge. */
    @Test
    void findsTheBiomesOfTheEnd() {
        Dimension end = end();
        for (int blockY : new int[]{-70, 64, 400}) {
            for (ResourceKey<Biome> biome : List.of(Biomes.END_HIGHLANDS, Biomes.END_BARRENS, Biomes.THE_END)) {
                assertFindsWhatVanillaFinds(end, new BlockPos(1500, blockY, -33), biome, BiomeScan.RADIUS);
            }
        }
    }

    /** At heights other than the origin's. */
    @Test
    void findsTheCavesOfTheOverworld() {
        Dimension overworld = dimension(preset(MultiNoiseBiomeSourceParameterLists.OVERWORLD),
                NoiseGeneratorSettings.OVERWORLD, -64, 319);
        Holder<Biome> wanted = overworld.biome(Biomes.LUSH_CAVES);
        BlockPos origin = new BlockPos(11, 200, -5);
        Pair<BlockPos, Holder<Biome>> expected = Objects.requireNonNull(
                overworld.vanilla(origin, wanted, BiomeScan.RADIUS), "there are no lush caves");
        assertNotEquals(origin.getY(), expected.getFirst().getY(), "the caves are no test of the height");
        assertEquals(expected, finish(overworld.scan(origin, wanted, BiomeScan.RADIUS),
                BiomeSearch.SAMPLES_PER_TURN));
    }

    /** The main island is further away than the radius. */
    @Test
    void endsWithoutAResult() {
        BlockPos origin = new BlockPos(200_000, 64, 0);
        Dimension end = end();
        assertNull(end.vanilla(origin, end.biome(Biomes.THE_END), SMALL_RADIUS));
        assertFindsWhatVanillaFinds(end, origin, Biomes.THE_END, SMALL_RADIUS);
    }

    @Test
    void looksAtNoMorePlacesThanAsked() {
        int[] asked = new int[1];
        Holder<Biome> other = BIOMES.getOrThrow(Biomes.PLAINS);
        BiomeScan scan = new BiomeScan((_, _, _) -> {
            asked[0]++;
            return other;
        }, Set.of(BIOMES.getOrThrow(Biomes.DESERT)), BlockPos.ZERO, 0, 255, BiomeScan.RADIUS);
        assertFalse(scan.advance(13));
        assertEquals(13, asked[0]);
        assertFalse(scan.advance(1));
        assertEquals(14, asked[0]);
    }
}
