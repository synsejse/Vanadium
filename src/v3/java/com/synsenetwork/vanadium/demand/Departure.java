package com.synsenetwork.vanadium.demand;

/** Chunks that a source has left and that still count for it. {@link PlayerDemand} owns it. Server thread. */
final class Departure {
    /** Packed positions. */
    final long[] chunks;

    /** What the source had before, with all of them. */
    final ChunkSquare left;

    /** In the order of the requests: it waits for those with a lower one. */
    final long number;

    /** Of the first chunk that still counts. */
    int next;

    Departure(long[] chunks, ChunkSquare left, long number) {
        this.chunks = chunks;
        this.left = left;
        this.number = number;
    }
}
