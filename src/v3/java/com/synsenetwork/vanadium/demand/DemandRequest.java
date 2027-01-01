package com.synsenetwork.vanadium.demand;

import it.unimi.dsi.fastutil.longs.LongArrays;
import net.minecraft.world.level.NaturalSpawner;
import org.jspecify.annotations.Nullable;

/**
 * What the server thread asks a {@link DemandSource}'s turn to plan. Each is an object of its own, which tells the
 * answer to it from those to earlier ones. Nobody changes the array any more.
 *
 * @param installed     what the level counts for the source, or null if that is nothing. An answer that was never
 *                      installed doesn't show here
 * @param target        what the source wants instead, or null if it ends
 * @param unloaded      packed positions in {@code installed}, of which the last ones may still need a ticket
 * @param firstUnloaded the index of the first of those
 */
record DemandRequest(@Nullable ChunkSquare installed, @Nullable ChunkSquare target, long[] unloaded,
                     int firstUnloaded) {
    /** Reads nothing but this request. Any thread. */
    DemandChange plan() {
        SquareChange view = SquareChange.between(this.installed, this.target);
        long[] loadingOrder = this.target == null
                ? LongArrays.EMPTY_ARRAY
                : this.nearestFirst(this.target, view.entering());
        return new DemandChange(this, view, this.changeWithin(NaturalSpawner.SPAWN_DISTANCE_CHUNK),
                this.changeWithin(NaturalSpawner.INSCRIBED_SQUARE_SPAWN_DISTANCE_CHUNK), loadingOrder);
    }

    private SquareChange changeWithin(int radius) {
        return SquareChange.between(this.installed == null ? null : this.installed.withRadius(radius),
                this.target == null ? null : this.target.withRadius(radius));
    }

    /** The entering chunks and the unloaded ones that stay, which are never the same. */
    private long[] nearestFirst(ChunkSquare target, long[] entering) {
        // First how many there are at each distance, one place further on, and then where the next of each goes.
        int[] next = new int[target.radius() + 2];
        for (long chunk : entering) {
            next[target.distanceTo(chunk) + 1]++;
        }
        for (int i = this.firstUnloaded; i < this.unloaded.length; i++) {
            if (target.contains(this.unloaded[i])) {
                next[target.distanceTo(this.unloaded[i]) + 1]++;
            }
        }
        for (int distance = 1; distance < next.length; distance++) {
            next[distance] += next[distance - 1];
        }

        long[] order = new long[next[next.length - 1]];
        for (int i = this.firstUnloaded; i < this.unloaded.length; i++) {
            if (target.contains(this.unloaded[i])) {
                order[next[target.distanceTo(this.unloaded[i])]++] = this.unloaded[i];
            }
        }
        for (long chunk : entering) {
            order[next[target.distanceTo(chunk)]++] = chunk;
        }
        return order;
    }
}
