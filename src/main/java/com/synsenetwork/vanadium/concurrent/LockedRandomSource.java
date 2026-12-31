package com.synsenetwork.vanadium.concurrent;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/** A random source for several threads, whose draws interleave: each is made under the monitor of {@link #source}. */
public final class LockedRandomSource implements RandomSource {
    private final RandomSource source;

    public LockedRandomSource(RandomSource source) {
        this.source = source;
    }

    @Override
    public RandomSource fork() {
        synchronized (this.source) {
            return this.source.fork();
        }
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        synchronized (this.source) {
            return this.source.forkPositional();
        }
    }

    @Override
    public void setSeed(long seed) {
        synchronized (this.source) {
            this.source.setSeed(seed);
        }
    }

    @Override
    public int nextInt() {
        synchronized (this.source) {
            return this.source.nextInt();
        }
    }

    @Override
    public int nextInt(int bound) {
        synchronized (this.source) {
            return this.source.nextInt(bound);
        }
    }

    @Override
    public long nextLong() {
        synchronized (this.source) {
            return this.source.nextLong();
        }
    }

    @Override
    public boolean nextBoolean() {
        synchronized (this.source) {
            return this.source.nextBoolean();
        }
    }

    @Override
    public float nextFloat() {
        synchronized (this.source) {
            return this.source.nextFloat();
        }
    }

    @Override
    public double nextDouble() {
        synchronized (this.source) {
            return this.source.nextDouble();
        }
    }

    @Override
    public double nextGaussian() {
        synchronized (this.source) {
            return this.source.nextGaussian();
        }
    }
}
