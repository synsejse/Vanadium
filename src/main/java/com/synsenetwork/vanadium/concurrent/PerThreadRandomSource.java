package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.tick.TickThread;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;

/**
 * A level-wide random source that gives every thread its own unsynchronized generator.
 *
 * <p>Vanilla's level random is one shared generator; with parallel random ticks, scheduled ticks and entity AI it
 * became one contended monitor. Callers never relied on a shared sequence (the seed is unique per level instance), so
 * independent streams keep the distribution without coordination. {@link #setSeed} reseeds only the calling thread's
 * stream.
 *
 * <p>A worker keeps the stream of the source it last drew from on its {@link TickThread}, and the thread that made the
 * source (the server thread) has one in a field, so spawning and chunk ticks look nothing up in a {@code ThreadLocal}.
 */
public final class PerThreadRandomSource implements RandomSource {
    /** 2^64 divided by the golden ratio: tells the seeds of threads apart whose ids differ by one. */
    private static final long THREAD_SEED_STEP = 0x9E3779B97F4A7C15L;

    private final Thread ownerThread = Thread.currentThread();
    private final RandomSource ownerRandom;
    private final ThreadLocal<RandomSource> local;

    public PerThreadRandomSource(long seed) {
        this.ownerRandom = new SingleThreadedRandomSource(seed);
        this.local = ThreadLocal.withInitial(() -> new SingleThreadedRandomSource(
                seed ^ (Thread.currentThread().threadId() * THREAD_SEED_STEP)));
    }

    /** The calling thread's generator. */
    public RandomSource current() {
        Thread thread = Thread.currentThread();
        if (thread instanceof TickThread worker) {
            if (worker.randomOwner != this) {
                worker.random = this.local.get();
                worker.randomOwner = this;
            }
            return (RandomSource) worker.random;
        }
        return thread == this.ownerThread ? this.ownerRandom : this.local.get();
    }

    @Override
    public RandomSource fork() {
        return this.current().fork();
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        return this.current().forkPositional();
    }

    @Override
    public void setSeed(long seed) {
        this.current().setSeed(seed);
    }

    @Override
    public int nextInt() {
        return this.current().nextInt();
    }

    @Override
    public int nextInt(int bound) {
        return this.current().nextInt(bound);
    }

    @Override
    public long nextLong() {
        return this.current().nextLong();
    }

    @Override
    public boolean nextBoolean() {
        return this.current().nextBoolean();
    }

    @Override
    public float nextFloat() {
        return this.current().nextFloat();
    }

    @Override
    public double nextDouble() {
        return this.current().nextDouble();
    }

    @Override
    public double nextGaussian() {
        return this.current().nextGaussian();
    }
}
