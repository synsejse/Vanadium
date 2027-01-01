package com.synsenetwork.vanadium.randomtick;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

/**
 * Draws the next random ticks of one chunk, and first finds the blocks for them in the sections that were copied. It
 * only has copies, so it doesn't keep the chunk. It changes nothing and has no clock, so it also runs while the game is
 * frozen. {@link TickColumns} runs what it has drawn.
 */
final class DrawTurn implements Turn {
    /** That one turn looks through. A chunk with more has several turns. Chosen, not measured. */
    private static final int MAX_SECTIONS = 4;

    private final int chunkX;
    private final int chunkZ;
    private final TickingBlocks blocks;
    private final DrawGate gate;
    private final int speed;
    private final long seed;

    /** By section index. Each place that is null here has a copy. The turns' until they are drawn from. */
    private final @Nullable TickingSpots[] spots;
    private final @Nullable PackedSection[] copies;

    /** The turns'. */
    private int nextSection;

    /** Null until the last turn is over. */
    private volatile @Nullable DrawnTicks drawn;

    /** Keeps the arrays, which nobody else changes any more. */
    DrawTurn(int chunkX, int chunkZ, TickingBlocks blocks, DrawGate gate, int speed, long seed,
             @Nullable TickingSpots[] spots, @Nullable PackedSection[] copies) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.blocks = blocks;
        this.gate = gate;
        this.speed = speed;
        this.seed = seed;
        this.spots = spots;
        this.copies = copies;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        int left = MAX_SECTIONS;
        for (; this.nextSection < this.copies.length; this.nextSection++) {
            PackedSection copy = this.copies[this.nextSection];
            if (copy == null) {
                continue;
            }
            if (left == 0) {
                handle.signal();
                return;
            }

            left--;
            this.spots[this.nextSection] = copy.spots(this.blocks);
            this.copies[this.nextSection] = null;
        }

        DrawnTicks result = new TickDraw(this.speed, this.spots, this.seed).draw();
        this.gate.drawn(this.chunkX, this.chunkZ);
        this.drawn = result;
        handle.retire();
    }

    /** Any thread. */
    @Nullable DrawnTicks drawn() {
        return this.drawn;
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the draw of random ticks for chunk " + this.chunkX + " " + this.chunkZ;
    }
}
