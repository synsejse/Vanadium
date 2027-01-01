package com.synsenetwork.vanadium.randomtick;

/**
 * The random ticks of one chunk for some game ticks ahead, which a {@link TickDraw} has chosen. Immutable. Each is a
 * hit, an int for a block or for a column of the chunk that gets precipitation.
 */
final class DrawnTicks {
    private static final int POSITION_BITS = 12;

    private final int speed;
    private final int tries;
    private final TickingSpots[] spots;

    /** In the order of their game ticks. */
    private final int[] hits;

    /** For each game tick, where its hits end. */
    private final int[] ends;

    /** Keeps the arrays. */
    DrawnTicks(int speed, int tries, TickingSpots[] spots, int[] hits, int[] ends) {
        this.speed = speed;
        this.tries = tries;
        this.spots = spots;
        this.hits = hits;
        this.ends = ends;
    }

    /** @param position in the section, as in {@link TickingSpots} */
    static int blockHit(int sectionIndex, int position) {
        return sectionIndex << POSITION_BITS | position;
    }

    /** @param column z and x in the chunk, with four bits each */
    static int precipitationHit(int column) {
        return ~column;
    }

    static boolean isPrecipitation(int hit) {
        return hit < 0;
    }

    static int columnOf(int hit) {
        return ~hit;
    }

    static int sectionOf(int hit) {
        return hit >>> POSITION_BITS;
    }

    static int positionOf(int hit) {
        return hit & (1 << POSITION_BITS) - 1;
    }

    /** The game rule's value that they were drawn for. */
    int speed() {
        return this.speed;
    }

    /** Whether the chunk gets less than the game rule asks for, as that would be too much for one game tick. */
    boolean isThinned() {
        return this.tries < this.speed;
    }

    /** By section index. Not to be changed. */
    TickingSpots[] spots() {
        return this.spots;
    }

    /** How many game ticks it is for. */
    int ticks() {
        return this.ends.length;
    }

    /** The index after the last hit of this game tick. */
    int end(int tick) {
        return this.ends[tick];
    }

    int hit(int index) {
        return this.hits[index];
    }
}
