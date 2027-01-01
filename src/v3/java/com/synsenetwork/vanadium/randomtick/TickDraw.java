package com.synsenetwork.vanadium.randomtick;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.IntArrayList;

/**
 * Chooses the random ticks of one chunk. In each game tick vanilla picks as many positions of a section as the game
 * rule says, and most of them have nothing to tick. This skips right to the next pick that hits something, by drawing
 * how many miss before it. Each block has the same chance as in vanilla, and can be hit twice in a game tick as well.
 *
 * <p>Its work depends on the hits, which are bounded, and not on the game rule. One per draw, on any thread.
 */
final class TickDraw {
    /** How many game ticks it looks ahead where little is hit. Chosen, not measured. */
    static final int MAX_TICKS = 80;

    /** About so many hits are drawn at once, and a chunk has in one game tick, on average. Chosen, not measured. */
    static final int HITS = 1024;
    static final int HITS_PER_TICK = 512;

    /** Vanilla's: one try in so many looks for snow and ice. */
    private static final double PRECIPITATION_CHANCE = 1.0 / 48;
    private static final int COLUMNS = 16 * 16;

    /** From one random number to the next, as in SplitMix64. */
    private static final long RANDOM_STEP = 0x9E3779B97F4A7C15L;

    private final int speed;
    private final TickingSpots[] spots;

    /**
     * What each section gets in a game tick, which is less than the speed if that would hit too much. Precipitation
     * alone keeps it so low that all tries of a draw fit an int.
     */
    private final int tries;
    private final int ticks;

    /** How many hits each game tick has. */
    private final int[] counts;

    /** The hits section by section, and the game tick of each. */
    private final IntArrayList hits = new IntArrayList();
    private final IntArrayList hitTicks = new IntArrayList();

    private long random;

    /**
     * @param speed the game rule's value, at least 1
     * @param spots by section index. The result keeps the array
     */
    TickDraw(int speed, TickingSpots[] spots, long seed) {
        if (speed < 1) {
            throw new IllegalArgumentException("nothing is drawn for a random tick speed of " + speed);
        }

        this.speed = speed;
        this.spots = spots;
        this.random = seed;

        double hitsPerTry = PRECIPITATION_CHANCE;
        for (TickingSpots section : spots) {
            hitsPerTry += (double) section.count() / TickingSpots.BLOCKS;
        }
        // Less for all sections alike, so that none of them gets its ticks at the expense of another.
        this.tries = Math.clamp((long) (HITS_PER_TICK / hitsPerTry), 1, speed);
        this.ticks = Math.clamp((long) (HITS / (hitsPerTry * this.tries)), 1, MAX_TICKS);
        this.counts = new int[this.ticks];
    }

    DrawnTicks draw() {
        this.drawPrecipitation();
        for (int i = 0; i < this.spots.length; i++) {
            if (this.spots[i].count() > 0) {
                this.drawBlocks(i, this.spots[i]);
            }
        }
        return this.sorted();
    }

    private void drawPrecipitation() {
        int total = this.tries * this.ticks;
        for (int next = this.skip(0, total, PRECIPITATION_CHANCE); next < total;
                next = this.skip(next + 1, total, PRECIPITATION_CHANCE)) {
            this.add(next, DrawnTicks.precipitationHit(this.nextInt(COLUMNS)));
        }
    }

    private void drawBlocks(int sectionIndex, TickingSpots section) {
        double chance = (double) section.count() / TickingSpots.BLOCKS;
        int total = this.tries * this.ticks;
        for (int next = this.skip(0, total, chance); next < total; next = this.skip(next + 1, total, chance)) {
            int position = section.position(this.nextInt(section.count()));
            this.add(next, DrawnTicks.blockHit(sectionIndex, position));
        }
    }

    /** The first try from this one on that hits, or {@code total} if none does before that. */
    private int skip(int from, int total, double chance) {
        // A chance of 1 makes this a division by minus infinity, which skips nothing.
        double misses = Math.floor(Math.log(1 - this.nextDouble()) / Math.log1p(-chance));
        return misses >= total - from ? total : from + (int) misses;
    }

    private void add(int tryIndex, int hit) {
        int tick = tryIndex / this.tries;
        this.counts[tick]++;
        this.hitTicks.add(tick);
        this.hits.add(hit);
    }

    /** By game tick. Within one, the hits of a section stay in the order in which they were drawn. */
    private DrawnTicks sorted() {
        int[] next = new int[this.ticks];
        for (int tick = 1; tick < this.ticks; tick++) {
            next[tick] = next[tick - 1] + this.counts[tick - 1];
        }

        int[] sorted = new int[this.hits.size()];
        for (int i = 0; i < sorted.length; i++) {
            sorted[next[this.hitTicks.getInt(i)]++] = this.hits.getInt(i);
        }
        // Each place has moved on to where the hits of its game tick end.
        return new DrawnTicks(this.speed, this.tries, this.spots, sorted, next);
    }

    /** From 0 to less than 1. */
    private double nextDouble() {
        return (this.nextLong() >>> 11) * 0x1.0p-53;
    }

    /** From 0 to {@code bound} - 1. */
    private int nextInt(int bound) {
        return (int) ((this.nextLong() >>> 33) * bound >>> 31);
    }

    private long nextLong() {
        this.random += RANDOM_STEP;
        return HashCommon.murmurHash3(this.random);
    }
}
