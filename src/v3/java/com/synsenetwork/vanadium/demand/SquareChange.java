package com.synsenetwork.vanadium.demand;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * The difference between two squares, as packed chunk positions row by row. Nobody changes the arrays any more.
 *
 * @param entering those that only the second one has
 * @param leaving  those that only the first one has
 */
record SquareChange(long[] entering, long[] leaving) {
    private static final SquareChange NONE = new SquareChange(LongArrays.EMPTY_ARRAY, LongArrays.EMPTY_ARRAY);

    /** Null stands for no chunks. */
    static SquareChange between(@Nullable ChunkSquare from, @Nullable ChunkSquare to) {
        return Objects.equals(from, to) ? NONE : new SquareChange(onlyIn(to, from), onlyIn(from, to));
    }

    private static long[] onlyIn(@Nullable ChunkSquare square, @Nullable ChunkSquare other) {
        if (square == null) {
            return LongArrays.EMPTY_ARRAY;
        }

        LongArrayList chunks = new LongArrayList();
        for (int z = square.centreZ() - square.radius(); z <= square.centreZ() + square.radius(); z++) {
            for (int x = square.centreX() - square.radius(); x <= square.centreX() + square.radius(); x++) {
                long chunk = ChunkPos.pack(x, z);
                if (other == null || !other.contains(chunk)) {
                    chunks.add(chunk);
                }
            }
        }
        return chunks.toLongArray();
    }
}
