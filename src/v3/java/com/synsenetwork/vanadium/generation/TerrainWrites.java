package com.synsenetwork.vanadium.generation;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * The calling thread's hold on all sections of a chunk, for as long as it builds the surface or carves. It locks each
 * section once, as vanilla does to fill the chunk with noise, instead of once more for every block. Another thread that
 * locks one of them meanwhile fails at once, and the owner goes on.
 *
 * <p>Nobody else has business in these sections meanwhile. {@code GenerationChunkHolder.acquireStatusBump} starts the
 * terrain of a chunk once. Its step writes to no other chunk, and the features of the neighbours, which do, wait for
 * it in {@code ChunkPyramid}. The holder's save waits for the whole generation task.
 */
public final class TerrainWrites implements AutoCloseable {
    /** Final, because other threads read it without any other order. */
    private final Thread owner = Thread.currentThread();

    private final PalettedContainer<?>[] states;

    /** How many of them, from the first on, are locked. */
    private int locked;

    private TerrainWrites(PalettedContainer<?>[] states) {
        this.states = states;
    }

    /** Fails at once if another thread has one of the sections. The same thread has to close it. */
    public static TerrainWrites begin(ChunkAccess chunk) {
        LevelChunkSection[] sections = chunk.getSections();
        PalettedContainer<?>[] states = new PalettedContainer<?>[sections.length];
        for (int i = 0; i < sections.length; i++) {
            states[i] = sections[i].getStates();
        }
        return begin(states);
    }

    /** Of sections without a chunk, for tests. */
    static TerrainWrites begin(PalettedContainer<?>... states) {
        TerrainWrites writes = new TerrainWrites(states);
        try {
            writes.lock();
        } catch (RuntimeException failure) {
            // The sections before the one that failed would stay locked.
            try {
                writes.close();
            } catch (RuntimeException another) {
                failure.addSuppressed(another);
            }
            throw failure;
        }
        return writes;
    }

    private void lock() {
        for (PalettedContainer<?> container : this.states) {
            TerrainStatesAccess access = (TerrainStatesAccess) container;
            TerrainWrites current = access.vanadium$terrainWrites();
            // It would let the thread pass without locking, and then be unlocked twice.
            if (current != null && current.isCallers()) {
                throw new IllegalStateException("this thread has the section already");
            }

            container.acquire();
            access.vanadium$setTerrainWrites(this);
            this.locked++;
        }
    }

    /** Whether the calling thread is the owner. Any thread. */
    public boolean isCallers() {
        return this.owner == Thread.currentThread();
    }

    /** Throws what unlocking a section failed with, after trying all of them. Calling it again does nothing. */
    @Override
    public void close() {
        if (!this.isCallers()) {
            throw new IllegalStateException("the sections belong to " + this.owner.getName());
        }

        RuntimeException failure = null;
        while (this.locked > 0) {
            this.locked--;
            PalettedContainer<?> container = this.states[this.locked];
            ((TerrainStatesAccess) container).vanadium$setTerrainWrites(null);
            try {
                container.release();
            } catch (RuntimeException collision) {
                if (failure == null) {
                    failure = collision;
                } else {
                    failure.addSuppressed(collision);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
