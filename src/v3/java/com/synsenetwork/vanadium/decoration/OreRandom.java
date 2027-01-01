package com.synsenetwork.vanadium.decoration;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.BitRandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;

/**
 * The random numbers of one {@link OreAssembly#assemble}. After each {@link #setFeatureSeed} they are those of a new
 * {@code WorldgenRandom} over an {@link XoroshiroRandomSource}, as vanilla decorates with. That one takes a monitor
 * and makes three objects each time it gets a seed, which here happens for every ore in every chunk around.
 *
 * <p>Belongs to one thread.
 */
final class OreRandom implements BitRandomSource {
    /** Between the seeds of two generation steps, as in vanilla. */
    private static final int SEEDS_PER_STEP = 10000;

    private final long worldSeed;

    /** How the coordinates of a chunk go into its seed. They follow from the world's seed alone. */
    private final long scaleX;
    private final long scaleZ;

    private final MarsagliaPolarGaussian gaussians = new MarsagliaPolarGaussian(this);

    /** The state of Xoroshiro128++. */
    private long stateLow;
    private long stateHigh;

    OreRandom(long worldSeed) {
        this.worldSeed = worldSeed;
        this.setSeed(worldSeed);
        this.scaleX = this.nextLong() | 1L;
        this.scaleZ = this.nextLong() | 1L;
    }

    /**
     * Vanilla's seed for all features of a chunk. Leaves the random numbers as they are.
     *
     * @param blockX the chunk's lowest
     * @param blockZ the chunk's lowest
     */
    long decorationSeed(int blockX, int blockZ) {
        return blockX * this.scaleX + blockZ * this.scaleZ ^ this.worldSeed;
    }

    /** Starts the random numbers of one feature in one chunk. */
    void setFeatureSeed(long decorationSeed, int index, int step) {
        this.setSeed(decorationSeed + index + SEEDS_PER_STEP * step);
    }

    /**
     * Also forgets the second number of a pair of {@linkplain #nextGaussian() gaussians}, which vanilla's keeps. It
     * would come from the chunk before, and that is another one for each chunk that a vein reaches.
     */
    @Override
    public void setSeed(long seed) {
        long low = seed ^ RandomSupport.SILVER_RATIO_64;
        // Never both zero, which would be no state. They differ, and the mixing keeps them apart.
        this.stateLow = RandomSupport.mixStafford13(low);
        this.stateHigh = RandomSupport.mixStafford13(low + RandomSupport.GOLDEN_RATIO_64);
        this.gaussians.reset();
    }

    private long nextState() {
        long low = this.stateLow;
        long high = this.stateHigh ^ this.stateLow;
        long result = Long.rotateLeft(low + this.stateHigh, 17) + low;
        this.stateLow = Long.rotateLeft(low, 49) ^ high ^ high << 21;
        this.stateHigh = Long.rotateLeft(high, 28);
        return result;
    }

    /** All other numbers are made from these, as vanilla's are, so a long takes two states. */
    @Override
    public int next(int bits) {
        return (int) (this.nextState() >>> Long.SIZE - bits);
    }

    @Override
    public double nextGaussian() {
        return this.gaussians.nextGaussian();
    }

    @Override
    public RandomSource fork() {
        return new XoroshiroRandomSource(this.nextState(), this.nextState());
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        return new XoroshiroRandomSource.XoroshiroPositionalRandomFactory(this.nextState(), this.nextState());
    }
}
