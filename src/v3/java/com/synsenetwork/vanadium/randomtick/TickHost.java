package com.synsenetwork.vanadium.randomtick;

/**
 * The live chunks that {@link TickColumns} reads and ticks. Tests have one without a level. Host.
 *
 * @param <C> a chunk, by identity
 */
interface TickHost<C> {
    /** Whether the level still has this very chunk, and would give it random ticks. */
    boolean isTicking(C chunk);

    int sectionCount(C chunk);

    /** Whether any block of the section has random ticks. */
    boolean hasTicking(C chunk, int sectionIndex);

    /** Changes with every block of the section that changes. */
    int edits(C chunk, int sectionIndex);

    PackedSection copy(C chunk, int sectionIndex);

    long nextSeed();

    /**
     * Ticks the block that is there, if it has random ticks.
     *
     * @param position in the section, as in {@link TickingSpots}
     */
    void tickBlock(C chunk, int sectionIndex, int position);

    /** @param column z and x in the chunk, with four bits each */
    void tickPrecipitation(C chunk, int column);
}
