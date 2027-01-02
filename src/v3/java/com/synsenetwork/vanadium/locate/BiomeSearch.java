package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import org.jspecify.annotations.Nullable;

/**
 * Does a {@link BiomeScan} in {@link TurnPriority#BACKGROUND} turns, which share their workers with the generation.
 * Consecutive turns may run on different workers. So the search takes its {@linkplain BiomeHintAccess hint} along and
 * leaves the worker's own behind: both the search and what the worker generates next find what they would have without
 * each other.
 *
 * <p>An exception of the scan ends the search and not the server, as it does in vanilla's command.
 */
final class BiomeSearch implements Turn, LocateSearch {
    /** In one turn. Chosen, not measured. */
    static final int SAMPLES_PER_TURN = 1024;

    private final BiomeScan scan;

    /** Null for a level whose biomes don't depend on a hint. */
    private final @Nullable BiomeHintAccess hints;
    private final LocateGate gate;

    /** The turn's, between two turns. */
    private @Nullable Object hint;

    /** Written by the last turn before {@link #isOver}. */
    private @Nullable RuntimeException failure;

    /** After it only the server thread reads the scan. */
    private volatile boolean isOver;

    /** The server thread's. */
    private @Nullable TurnHandle handle;

    private BiomeSearch(BiomeScan scan, @Nullable BiomeHintAccess hints, LocateGate gate) {
        this.scan = scan;
        this.hints = hints;
        this.gate = gate;
        this.hint = hints == null ? null : hints.vanadium$biomeHint();
    }

    /**
     * Begins to search. It goes on from the calling thread's hint, as vanilla's search on this thread would.
     *
     * @return null if the pool is full or closed
     */
    static @Nullable BiomeSearch start(TurnPool pool, BiomeScan scan, @Nullable BiomeHintAccess hints,
                                       LocateGate gate) {
        BiomeSearch search = new BiomeSearch(scan, hints, gate);
        int home = Math.floorMod(scan.origin().hashCode(), pool.workerCount());
        TurnHandle handle = pool.admit(TurnPriority.BACKGROUND, home, search);
        if (handle == null) {
            return null;
        }
        search.handle = handle;
        handle.signal();
        return search;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        // The clock signals every owner when it goes on, also one that has nothing left to do.
        if (this.isOver) {
            return;
        }

        this.gate.beginTurn(this.scan.origin());
        try {
            if (!this.scanWithHint()) {
                handle.signal();
                return;
            }
        } catch (RuntimeException e) {
            this.failure = e;
        }
        this.isOver = true;
    }

    private boolean scanWithHint() {
        if (this.hints == null) {
            return this.scan.advance(SAMPLES_PER_TURN);
        }

        Object workersHint = this.hints.vanadium$biomeHint();
        this.hints.vanadium$setBiomeHint(this.hint);
        try {
            return this.scan.advance(SAMPLES_PER_TURN);
        } finally {
            this.hint = this.hints.vanadium$biomeHint();
            this.hints.vanadium$setBiomeHint(workersHint);
        }
    }

    /** @throws IllegalStateException if the scan has failed */
    @Override
    public boolean advance() {
        if (!this.isOver) {
            return false;
        }
        if (this.failure != null) {
            throw new IllegalStateException("the search for a biome failed on a worker", this.failure);
        }
        return true;
    }

    @Override
    public @Nullable Pair<BlockPos, Holder<Biome>> found() {
        return this.scan.found();
    }

    /** A turn that runs is the last one. Nobody waits for it, and what it finds is dropped. */
    @Override
    public void close() {
        if (this.handle != null) {
            this.handle.retire();
        }
    }

    /** For reports of the turns. */
    @Override
    public String toString() {
        return "the search for a biome around " + this.scan.origin().toShortString();
    }
}
