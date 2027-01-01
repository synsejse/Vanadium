package com.synsenetwork.vanadium.poi;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;

/**
 * A way that a villager walks, and whether the blocks around it have changed since it was last checked. In vanilla the
 * navigation searches for another path at once when one does. Server thread.
 */
public final class WalkRoute {
    /** Between two checks, in game ticks: as often as vanilla searches again. */
    private static final int CHECK_INTERVAL = 20;

    private final Path path;
    private final BlockPos target;
    private boolean changed;
    private boolean blocked;

    /** In game time. */
    private long nextCheck;

    /** @param target where the villager wanted to go when it asked for the way. The path may end before */
    WalkRoute(Path path, BlockPos target) {
        this.path = path;
        this.target = target;
    }

    public Path path() {
        return this.path;
    }

    BlockPos target() {
        return this.target;
    }

    /**
     * When blocks near a navigation's path have changed. Returns false if that isn't this route's, and vanilla has to
     * see to it.
     */
    public boolean noteChange(@Nullable Path followed) {
        if (followed != this.path) {
            return false;
        }
        this.changed = true;
        return true;
    }

    boolean isCheckDue(long gameTime) {
        return this.changed && gameTime >= this.nextCheck;
    }

    /** @param settled whether the check could tell; otherwise there is another one later */
    void noteCheck(long gameTime, boolean settled) {
        this.changed = !settled;
        this.nextCheck = gameTime + CHECK_INTERVAL;
    }

    /** Packed block positions of the places that are left, with the one that the villager comes from. */
    long[] remaining() {
        int first = Math.max(0, this.path.getNextNodeIndex() - 1);
        long[] places = new long[this.path.getNodeCount() - first];
        for (int i = 0; i < places.length; i++) {
            places[i] = this.path.getNodePos(first + i).asLong();
        }
        return places;
    }

    void block() {
        this.blocked = true;
    }

    /** Whether the villager had to stop because it can't follow the way to its end any more. */
    boolean isBlocked() {
        return this.blocked;
    }
}
