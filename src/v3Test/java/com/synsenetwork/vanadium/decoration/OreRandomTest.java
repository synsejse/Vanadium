package com.synsenetwork.vanadium.decoration;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Against vanilla's own random, a new one for each feature. Equal numbers are equal to the last bit. */
final class OreRandomTest {
    /** Also the two constants that vanilla mixes into a seed, which make one half of the state zero. */
    private static final long[] SEEDS = {0, 1, -1, 42, -7_379_792_620_528_906_219L, 1L << 32, 0xFFFF_FFFFL,
            7_640_891_576_956_012_809L, 7_640_891_576_956_012_809L ^ 7_046_029_254_386_353_131L, Long.MIN_VALUE,
            Long.MAX_VALUE};

    /** Both sides of zero, the last chunks of a world, and what an int can hold. */
    private static final int[] COORDINATES = {0, 16, -16, 4096, -4096, 29_999_968, -29_999_984, Integer.MAX_VALUE - 15,
            Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE + 16};

    /** Powers of two and others, also some for which vanilla often has to draw again. */
    private static final int[] BOUNDS = {1, 2, 3, 16, 17, 384, 1 << 30, (1 << 30) + 1, Integer.MAX_VALUE};

    private static final int ROUNDS = 20;

    private static WorldgenRandom vanillas() {
        return new WorldgenRandom(new XoroshiroRandomSource(0));
    }

    /** Every kind of number in turn. So one that uses up more or fewer states shifts all after it. */
    private static List<Number> draw(RandomSource random) {
        List<Number> drawn = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            drawn.add(random.nextLong());
            drawn.add(random.nextInt());
            for (int bound : BOUNDS) {
                drawn.add(random.nextInt(bound));
            }
            drawn.add(random.nextBoolean() ? 1 : 0);
            drawn.add(random.nextFloat());
            drawn.add(random.nextDouble());
            drawn.add(random.nextGaussian());
            drawn.add(random.nextIntBetweenInclusive(-64, 319));
            drawn.add(random.nextInt(-5, 12));
            drawn.add(random.triangle(1.0, 3.0));
            drawn.add(random.triangle(1.0F, 3.0F));
            random.consumeCount(round);
        }
        return drawn;
    }

    /** One object for all chunks, with other numbers drawn in between, as in an assembly. */
    @Test
    void chunksHaveVanillasSeeds() {
        for (long worldSeed : SEEDS) {
            OreRandom random = new OreRandom(worldSeed);
            for (int x : COORDINATES) {
                for (int z : COORDINATES) {
                    long expected = vanillas().setDecorationSeed(worldSeed, x, z);
                    assertEquals(expected, random.decorationSeed(x, z), () -> worldSeed + " at " + x + ", " + z);
                    random.setFeatureSeed(expected, 3, 6);
                    random.nextInt();
                }
            }
        }
    }

    @Test
    void featuresHaveVanillasNumbers() {
        OreRandom random = new OreRandom(5);
        for (long decorationSeed : SEEDS) {
            for (int index : new int[] {0, 1, 37, 9999}) {
                for (int step : new int[] {0, 6, 10}) {
                    WorldgenRandom vanillas = vanillas();
                    vanillas.setFeatureSeed(decorationSeed, index, step);
                    random.setFeatureSeed(decorationSeed, index, step);
                    assertEquals(draw(vanillas), draw(random),
                            () -> decorationSeed + ", feature " + index + " of step " + step);
                }
            }
        }
    }

    /** From the world's seed to the numbers of an ore, without a value of vanilla's in between. */
    @Test
    void chunksHaveVanillasNumbers() {
        for (long worldSeed : SEEDS) {
            OreRandom random = new OreRandom(worldSeed);
            for (int x : COORDINATES) {
                for (int z : COORDINATES) {
                    WorldgenRandom vanillas = vanillas();
                    vanillas.setFeatureSeed(vanillas.setDecorationSeed(worldSeed, x, z), 12, 6);
                    random.setFeatureSeed(random.decorationSeed(x, z), 12, 6);
                    for (int i = 0; i < ROUNDS; i++) {
                        assertEquals(vanillas.nextLong(), random.nextLong());
                        assertEquals(vanillas.nextInt(16), random.nextInt(16));
                    }
                }
            }
        }
    }

    /** Vanilla adds the lower half with its sign. Two halves put side by side would differ in every other long. */
    @Test
    void aLongIsTheSumOfTwoSignedHalves() {
        OreRandom longs = new OreRandom(0);
        OreRandom halves = new OreRandom(0);
        longs.setSeed(11);
        halves.setSeed(11);

        int negative = 0;
        for (int i = 0; i < 100; i++) {
            long upper = halves.nextInt();
            int lower = halves.nextInt();
            assertEquals((upper << 32) + lower, longs.nextLong());
            negative += lower < 0 ? 1 : 0;
        }
        assertTrue(negative > 0 && negative < 100);
    }

    /** Otherwise a chunk's numbers would depend on the chunk before it, and no neighbour would repeat them. */
    @Test
    void aSeedLeavesNothingOfTheOneBefore() {
        OreRandom random = new OreRandom(0);
        random.setFeatureSeed(1, 0, 6);
        random.nextGaussian();
        random.setFeatureSeed(2, 0, 6);

        WorldgenRandom vanillas = vanillas();
        vanillas.setFeatureSeed(2, 0, 6);
        assertEquals(vanillas.nextGaussian(), random.nextGaussian());
        assertEquals(draw(vanillas), draw(random));
    }

    @Test
    void forksAreVanillas() {
        OreRandom random = new OreRandom(0);
        WorldgenRandom vanillas = vanillas();
        random.setFeatureSeed(-3, 2, 6);
        vanillas.setFeatureSeed(-3, 2, 6);

        assertEquals(draw(vanillas.fork()), draw(random.fork()));
        BlockPos pos = new BlockPos(-17, -64, 29_999_999);
        assertEquals(draw(vanillas.forkPositional().at(pos)), draw(random.forkPositional().at(pos)));
        assertEquals(draw(vanillas), draw(random));
    }

    @Test
    void aBoundHasToBePositive() {
        OreRandom random = new OreRandom(0);
        assertThrows(IllegalArgumentException.class, () -> random.nextInt(0));
        assertThrows(IllegalArgumentException.class, () -> random.nextInt(Integer.MIN_VALUE));
    }
}
