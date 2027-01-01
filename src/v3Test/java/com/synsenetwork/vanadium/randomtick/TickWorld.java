package com.synsenetwork.vanadium.randomtick;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Chunks of one section, known by their names, in which every block has random ticks. Counts what happens to them. */
final class TickWorld implements TickHost<String> {
    /** The state of every block. */
    static final TickingBlocks BLOCKS = new TickingBlocks(new boolean[] {true});

    /** Those that don't tick, though their columns may still be there. */
    final Set<String> stopped = new HashSet<>();

    /** By chunk. Those without precipitation. */
    final Map<String, Integer> blocksTicked = new HashMap<>();
    final Map<String, Integer> copies = new HashMap<>();
    final Map<String, Integer> edits = new HashMap<>();

    /** What a block does when it ticks. */
    Consumer<String> onTick = _ -> {
    };

    /** The test's clock, and how long each block takes. */
    long nanos;
    long nanosPerBlock;

    private long seed;

    int ticked(String chunk) {
        return this.blocksTicked.getOrDefault(chunk, 0);
    }

    @Override
    public boolean isTicking(String chunk) {
        return !this.stopped.contains(chunk);
    }

    @Override
    public int sectionCount(String chunk) {
        return 1;
    }

    @Override
    public boolean hasTicking(String chunk, int sectionIndex) {
        return true;
    }

    @Override
    public int edits(String chunk, int sectionIndex) {
        return this.edits.getOrDefault(chunk, 0);
    }

    @Override
    public PackedSection copy(String chunk, int sectionIndex) {
        this.copies.merge(chunk, 1, Integer::sum);
        return new PackedSection(new int[] {0}, 0, new long[0]);
    }

    @Override
    public long nextSeed() {
        return this.seed++;
    }

    @Override
    public void tickBlock(String chunk, int sectionIndex, int position) {
        this.nanos += this.nanosPerBlock;
        this.blocksTicked.merge(chunk, 1, Integer::sum);
        this.onTick.accept(chunk);
    }

    @Override
    public void tickPrecipitation(String chunk, int column) {
        this.nanos += this.nanosPerBlock;
    }
}
