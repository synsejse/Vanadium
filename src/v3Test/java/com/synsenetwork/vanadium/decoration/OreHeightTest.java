package com.synsenetwork.vanadium.decoration;

import com.synsenetwork.vanadium.live.Reflection;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.heightproviders.BiasedToBottomHeight;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.heightproviders.TrapezoidHeight;
import net.minecraft.world.level.levelgen.heightproviders.UniformHeight;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class OreHeightTest {
    private static final int SEEDS = 200;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Of every kind. Each serves as a lower and as an upper end, so some ranges are empty or a single height. */
    private static final List<VerticalAnchor> ANCHORS = List.of(VerticalAnchor.absolute(-40),
            VerticalAnchor.absolute(81), VerticalAnchor.aboveBottom(-80), VerticalAnchor.aboveBottom(5),
            VerticalAnchor.belowTop(0), VerticalAnchor.belowTop(70), VerticalAnchor.relativeToSeaLevel(-9));

    private static final HolderLookup.Provider REGISTRIES = VanillaRegistries.createWorldLookup();

    /** Of a level with the Overworld's generator, which is cut off where the level ends. */
    static WorldGenerationContext overworldHeights(HolderLookup.Provider registries, int minY, int height) {
        NoiseBasedChunkGenerator generator = new NoiseBasedChunkGenerator(
                new FixedBiomeSource(registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS)),
                registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD));
        return new WorldGenerationContext(generator, LevelHeightAccessor.create(minY, height));
    }

    private static List<WorldGenerationContext> levels() {
        return List.of(overworldHeights(REGISTRIES, -64, 384), overworldHeights(REGISTRIES, 0, 64),
                overworldHeights(REGISTRIES, -32, 96));
    }

    private static WorldgenRandom random(long seed) {
        return new WorldgenRandom(new XoroshiroRandomSource(seed));
    }

    /** The random numbers after the height decide where the vein lies, so as many have to be used up. */
    private static void assertSamplesAreVanillas(HeightProvider provider, WorldGenerationContext level) {
        OreHeight height = OreHeight.of(provider);
        assertNotNull(height);
        for (long seed = 0; seed < SEEDS; seed++) {
            WorldgenRandom expected = random(seed);
            WorldgenRandom actual = random(seed);
            assertEquals(provider.sample(expected, level), height.sample(actual, level), provider::toString);
            assertEquals(expected.nextLong(), actual.nextLong(), provider::toString);
        }
    }

    /** One object for levels of different heights, as if they had the same generator. */
    @Test
    void levelsShareVanillasHeights() {
        List<HeightProvider> providers = new ArrayList<>();
        for (VerticalAnchor lowest : ANCHORS) {
            for (VerticalAnchor highest : ANCHORS) {
                providers.add(UniformHeight.of(lowest, highest));
            }
        }
        for (WorldGenerationContext level : levels()) {
            providers.forEach(provider -> assertSamplesAreVanillas(provider, level));
        }
    }

    /** Vanilla warns of an empty range for each sample, so there is none here. Plateaus up to past the whole range. */
    @Test
    void plateausAreVanillas() {
        for (WorldGenerationContext level : levels()) {
            for (int plateau : new int[] {0, 1, 8, 41, 42, 43, 1000}) {
                assertSamplesAreVanillas(TrapezoidHeight.of(VerticalAnchor.absolute(-10), VerticalAnchor.absolute(32),
                        plateau), level);
                assertSamplesAreVanillas(TrapezoidHeight.of(VerticalAnchor.aboveBottom(-80),
                        VerticalAnchor.aboveBottom(81), plateau), level);
            }
        }
    }

    /** Every level's workers have the same provider, and its set of warnings is a plain one. */
    @Test
    void anEmptyRangeLeavesNoTraceInTheProvider() {
        UniformHeight provider = UniformHeight.of(VerticalAnchor.absolute(40), VerticalAnchor.belowTop(0));
        OreHeight height = OreHeight.of(provider);
        assertNotNull(height);
        WorldGenerationContext tall = overworldHeights(REGISTRIES, -64, 384);
        WorldGenerationContext low = overworldHeights(REGISTRIES, -64, 64);
        assertFalse(height.isEmpty(tall));
        assertTrue(height.isEmpty(low));

        LongSet warnedFor = Reflection.get(Reflection.field(UniformHeight.class, "warnedFor"), provider);
        assertEquals(40, height.sample(random(1), low));
        assertTrue(warnedFor.isEmpty());

        // Otherwise the set says nothing about what was sampled.
        assertEquals(40, provider.sample(random(1), low));
        assertEquals(1, warnedFor.size());
    }

    @Test
    void otherProvidersStayVanillas() {
        assertNull(OreHeight.of(ConstantHeight.of(VerticalAnchor.absolute(3))));
        assertNull(OreHeight.of(BiasedToBottomHeight.of(VerticalAnchor.bottom(), VerticalAnchor.top(), 1)));
    }
}
