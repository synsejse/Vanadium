package com.synsenetwork.vanadium.tick;

import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.PerThreadRandomSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import org.jspecify.annotations.Nullable;

/**
 * A pool worker. Its fields are what tick code asks for so often that looking it up in a {@code ThreadLocal} would add
 * up. Only the thread itself touches them.
 */
public abstract class WorkerThread extends Thread {
    /** This thread's side of the entity wave, typed by {@link EntityOwnership}. */
    public @Nullable Object context;

    /** What this thread draws from the random numbers of any level ({@link PerThreadRandomSource}). */
    public final RandomSource random = new SingleThreadedRandomSource(RandomSupport.generateUniqueSeed());

    /** Who runs the wave whose tasks this thread runs, or null between waves. */
    CurrentWave.@Nullable Caller waveCaller;

    protected WorkerThread(String name) {
        super(name);
    }
}
