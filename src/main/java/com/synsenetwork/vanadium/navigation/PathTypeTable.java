package com.synsenetwork.vanadium.navigation;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.PathType;
import org.jspecify.annotations.Nullable;

/**
 * What a search for a path on land has found out: the path type of each block for its mob, which depends on all blocks
 * that the mob would take up there, and which the search asks for many times. Each thread has one table, so that a
 * search allocates none and finds it in the core's cache.
 *
 * <p>Searches are numbered, and an entry is only valid for the one that noted it. So the next one needn't clear the
 * table. A block takes the place of another with the same slot.
 */
public final class PathTypeTable {
    private static final int SLOTS = 2048;
    private static final ThreadLocal<PathTypeTable> LOCAL = ThreadLocal.withInitial(PathTypeTable::new);

    private long lastSearch;

    /** The search that noted an entry, by {@link #slot}. */
    private final long[] searches = new long[SLOTS];
    private final long[] positions = new long[SLOTS];
    private final @Nullable PathType[] types = new PathType[SLOTS];

    /** Only tests make one: a search uses its thread's. */
    PathTypeTable() {
    }

    public static PathTypeTable ofThread() {
        return LOCAL.get();
    }

    /** Returns the number of a search that begins. */
    public long beginSearch() {
        this.lastSearch++;
        return this.lastSearch;
    }

    /** What the search has noted for a block, or null if it hasn't yet. */
    public @Nullable PathType get(long search, int x, int y, int z) {
        int slot = slot(x, y, z);
        return this.searches[slot] == search && this.positions[slot] == BlockPos.asLong(x, y, z)
                ? this.types[slot] : null;
    }

    public void put(long search, int x, int y, int z, PathType type) {
        int slot = slot(x, y, z);
        this.searches[slot] = search;
        this.positions[slot] = BlockPos.asLong(x, y, z);
        this.types[slot] = type;
    }

    private static int slot(int x, int y, int z) {
        return (((x & 31) | ((z & 31) << 5) | ((y & 1) << 10)) ^ (((y >> 1) & 7) << 7)) & (SLOTS - 1);
    }
}
