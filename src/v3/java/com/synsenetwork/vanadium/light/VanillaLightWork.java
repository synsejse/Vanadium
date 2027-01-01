package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Counts the tasks that Minecraft's light engine of one level has been given and has finished, by chunk. So it can be
 * told whether its light around some chunks is settled, and whether anything there may have changed since.
 *
 * <p>Chunks share a limited number of counters. Two that do can only make each other look busier than they are.
 */
public final class VanillaLightWork {
    /** A power of two. Chosen, not measured. */
    private static final int COUNTERS = 1 << 12;

    /** Counted before the task is handed on, so that no task runs that isn't in here. */
    private final AtomicIntegerArray submitted = new AtomicIntegerArray(COUNTERS);

    /** Counted once the light that a task has changed is visible. */
    private final AtomicIntegerArray completed = new AtomicIntegerArray(COUNTERS);

    /** The chunks of the tasks in the engine's list, in its order. Light thread. */
    private final LongArrayFIFOQueue listed = new LongArrayFIFOQueue();

    /**
     * Any thread, for each task that Minecraft submits.
     *
     * @param chunk the packed position that the task is about; what it changes lies in this chunk and those beside it
     * @param list  puts the task into the engine's list, on the light thread
     * @return what to do in place of {@code list}
     */
    public Runnable submit(long chunk, Runnable list) {
        this.submitted.getAndIncrement(counter(chunk));
        return () -> {
            this.listed.enqueue(chunk);
            list.run();
        };
    }

    /**
     * Light thread, after the engine has run some of the first tasks in its list and published their light.
     *
     * @param left how many tasks are still in the list
     */
    public void complete(int left) {
        while (this.listed.size() > left) {
            this.completed.getAndIncrement(counter(this.listed.dequeueLong()));
        }
    }

    /** Light thread, when the engine is made to check a block of the chunk without a task of its own. */
    void addChecked(long chunk) {
        this.submitted.getAndIncrement(counter(chunk));
        this.completed.getAndIncrement(counter(chunk));
    }

    /**
     * Any thread. Grows with every task for one of the chunks, and wraps around: only whether two results for the same
     * chunks are equal means something.
     */
    int submitted(long[] chunks) {
        return sum(this.submitted, chunks);
    }

    /**
     * Any thread. Equal to what {@link #submitted} returns <em>afterwards</em> if the engine has nothing left to do
     * around the chunks.
     */
    int completed(long[] chunks) {
        return sum(this.completed, chunks);
    }

    /** Any thread. Whether the engine has nothing left to do around the chunks. For tests, which wait for it. */
    public boolean isSettled(long[] chunks) {
        int completed = this.completed(chunks);
        return completed == this.submitted(chunks);
    }

    private static int sum(AtomicIntegerArray counts, long[] chunks) {
        int sum = 0;
        for (long chunk : chunks) {
            sum += counts.get(counter(chunk));
        }
        return sum;
    }

    private static int counter(long chunk) {
        return (int) HashCommon.mix(chunk) & COUNTERS - 1;
    }
}
