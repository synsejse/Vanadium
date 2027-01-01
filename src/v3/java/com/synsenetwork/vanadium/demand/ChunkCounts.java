package com.synsenetwork.vanadium.demand;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;

/** How many sources have each chunk in their square, by packed position. Server thread. */
final class ChunkCounts {
    /** Has only chunks of at least one source. */
    private final Long2IntOpenHashMap counts = new Long2IntOpenHashMap();

    void install(SquareChange change) {
        this.add(change.entering());
        for (long chunk : change.leaving()) {
            this.remove(chunk);
        }
    }

    void add(long[] chunks) {
        for (long chunk : chunks) {
            this.counts.addTo(chunk, 1);
        }
    }

    /** For one source. Returns whether it was the last. */
    boolean remove(long chunk) {
        int before = this.counts.addTo(chunk, -1);
        if (before < 1) {
            throw new IllegalStateException("no source has the chunk " + chunk);
        }
        if (before == 1) {
            this.counts.remove(chunk);
        }
        return before == 1;
    }

    boolean contains(long chunk) {
        return this.counts.containsKey(chunk);
    }

    int size() {
        return this.counts.size();
    }

    /** Only valid until the next change. */
    LongIterator chunks() {
        return this.counts.keySet().iterator();
    }
}
