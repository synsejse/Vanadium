package com.synsenetwork.vanadium.randomtick;

import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Where a section has blocks with random ticks. Immutable, and without the blocks themselves. A position is that of
 * vanilla's block storage: y, z and x from the highest bits to the lowest, with four bits each.
 */
final class TickingSpots {
    static final int BLOCKS = SectionPos.SECTION_SIZE * SectionPos.SECTION_SIZE * SectionPos.SECTION_SIZE;

    static final TickingSpots NONE = new TickingSpots(new short[0], 0);

    /** Every position, as in an ocean of lava. */
    static final TickingSpots ALL = new TickingSpots(null, BLOCKS);

    /** Null if it is every position. */
    private final short @Nullable [] positions;
    private final int count;

    private TickingSpots(short @Nullable [] positions, int count) {
        this.positions = positions;
        this.count = count;
    }

    /** @param positions different ones, of which the first {@code count} are copied */
    static TickingSpots of(short[] positions, int count) {
        if (count == 0) {
            return NONE;
        }
        return count == BLOCKS ? ALL : new TickingSpots(Arrays.copyOf(positions, count), count);
    }

    int count() {
        return this.count;
    }

    /** @param index from 0 to {@link #count} - 1 */
    int position(int index) {
        return this.positions == null ? index : this.positions[index];
    }
}
