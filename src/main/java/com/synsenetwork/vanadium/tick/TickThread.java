package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.ThreadLocalRandom;

/**
 * A pool worker. Fields here give tick code per-thread state without a thread-local lookup; only the thread itself
 * touches them. They are typed by the packages that use them.
 */
public abstract class TickThread extends Thread {
    /** This thread's side of the entity wave ({@link com.synsenetwork.vanadium.concurrent.Interactions}). */
    public @Nullable Object context;

    /**
     * Cached {@link com.synsenetwork.vanadium.concurrent.PerThreadRandomSource} instance and this thread's stream for
     * it.
     */
    public @Nullable Object randomOwner;
    public @Nullable Object random;

    /** {@code Level.randValue}'s LCG state ({@link com.synsenetwork.vanadium.concurrent.PerThreadRandValue}). */
    public int randValue = ThreadLocalRandom.current().nextInt();

    /** Buffers for {@link com.synsenetwork.vanadium.concurrent.StableDistance#sortByDistance}. */
    public @Nullable Object sortScratch;

    /** Cached primary {@code CollectingNeighborUpdater} and this thread's delegate updater for it. */
    public @Nullable Object neighborUpdaterOwner;
    public @Nullable Object neighborUpdater;

    /** One-entry spawn potential charge cache ({@code NaturalSpawnerSpawnStateMixin}). */
    public @Nullable Object spawnChargeCache;

    /** Multi-cell candidate buffer of {@link com.synsenetwork.vanadium.entity.CrowdGrid}. */
    public @Nullable Object crowdScratch;

    /** Visited-block table of {@link com.synsenetwork.vanadium.entity.InsideBlockFastPath}. */
    public @Nullable Object insideBlockScratch;

    /** Spatial caches and node pool of {@link com.synsenetwork.vanadium.navigation.PathfindingFastPath}. */
    public @Nullable Object walkScratch;

    /** {@code BlockPos.MutableBlockPos} for non-reentrant block queries ({@code EntitySuffocationMixin}). */
    public @Nullable Object scratchPos;

    /** Who runs the wave whose tasks this thread runs, or null between waves. */
    CurrentWave.@Nullable Caller waveCaller;

    protected TickThread(String name) {
        super(name);
    }
}
