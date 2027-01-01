package com.synsenetwork.vanadium.generation;

import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The scratch buffers that the chunks of one {@code RandomState} leave for the next ones. A pool is in one place here,
 * or belongs to the one thread that took it out. Each place changes hands by CAS, so nobody ever waits: who finds no
 * pool makes one, and a pool that finds no place is left to the garbage collector. Any thread.
 */
public final class DensityPools {
    /** How many wait here at most, as in vanilla. Those in use don't count. */
    static final int CAPACITY = 16;

    /** How many collections in a row a buffer stays unused before the next one drops it, as in vanilla. */
    static final int MAX_BUFFER_AGE_TICKS = 20;

    /** Taken and filled from the front, so that what is no longer needed stays at the back, grows old and goes. */
    private final AtomicReferenceArray<@Nullable DensityBufferPool> places = new AtomicReferenceArray<>(CAPACITY);

    /** A pool that is the caller's alone until it {@linkplain #release releases} it. */
    public DensityBufferPool acquire() {
        for (int i = 0; i < CAPACITY; i++) {
            DensityBufferPool pool = this.take(i);
            if (pool != null) {
                return pool;
            }
        }
        return new DensityBufferPool(MAX_BUFFER_AGE_TICKS);
    }

    /** @param pool from {@link #acquire}, once each time, and not used by the caller any more */
    public void release(DensityBufferPool pool) {
        for (int i = 0; i < CAPACITY; i++) {
            if (this.places.get(i) == null && this.places.compareAndSet(i, null, pool)) {
                return;
            }
        }
    }

    /**
     * Ages the buffers that wait here by a tick and drops the old ones, and the pools without any. Takes out one pool
     * at a time, so that the others can be had meanwhile. One that changes its place during this may age by two ticks.
     */
    public void collectGarbage() {
        for (int i = 0; i < CAPACITY; i++) {
            DensityBufferPool pool = this.take(i);
            if (pool == null) {
                continue;
            }

            pool.garbageCollect();
            // Back to its own place: if it moved up to one whose pool is in use, all would get their turn and none
            // would ever grow old.
            if (!pool.isEmpty() && !this.places.compareAndSet(i, null, pool)) {
                this.release(pool);
            }
        }
    }

    /** Null if there is none, or another thread was faster. */
    private @Nullable DensityBufferPool take(int place) {
        DensityBufferPool pool = this.places.get(place);
        return pool != null && this.places.compareAndSet(place, pool, null) ? pool : null;
    }
}
