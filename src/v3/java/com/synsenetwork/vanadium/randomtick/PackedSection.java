package com.synsenetwork.vanadium.randomtick;

import org.jspecify.annotations.Nullable;

/**
 * The block states of one section as vanilla packs them, copied by a {@link StatesRecorder}. Nobody changes the arrays
 * any more, so a worker can look through the blocks. It is dropped after that.
 */
final class PackedSection {
    /** The state ids behind the packed values, or null if those are state ids themselves. */
    private final int @Nullable [] palette;

    /** 0 if all blocks are the same. */
    private final int bitsPerBlock;

    /** From the lowest bits of each long on. No value crosses two of them. */
    private final long[] words;

    PackedSection(int @Nullable [] palette, int bitsPerBlock, long[] words) {
        this.palette = palette;
        this.bitsPerBlock = bitsPerBlock;
        this.words = words;
    }

    /** Any thread. */
    TickingSpots spots(TickingBlocks blocks) {
        if (this.bitsPerBlock == 0) {
            return this.isTicking(0, blocks) ? TickingSpots.ALL : TickingSpots.NONE;
        }

        short[] positions = new short[TickingSpots.BLOCKS];
        int count = 0;
        int blocksPerWord = Long.SIZE / this.bitsPerBlock;
        long mask = (1L << this.bitsPerBlock) - 1;
        int lastValue = -1;
        boolean isTicking = false;
        for (int position = 0; position < TickingSpots.BLOCKS; position++) {
            int shift = position % blocksPerWord * this.bitsPerBlock;
            int value = (int) (this.words[position / blocksPerWord] >>> shift & mask);
            if (value != lastValue) {
                lastValue = value;
                isTicking = this.isTicking(value, blocks);
            }
            if (isTicking) {
                positions[count++] = (short) position;
            }
        }
        return TickingSpots.of(positions, count);
    }

    private boolean isTicking(int value, TickingBlocks blocks) {
        return blocks.isTicking(this.palette == null ? value : this.palette[value]);
    }
}
