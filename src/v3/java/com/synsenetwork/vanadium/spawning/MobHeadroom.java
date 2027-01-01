package com.synsenetwork.vanadium.spawning;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.world.entity.MobCategory;

/**
 * Where more mobs may spawn in one tick: the {@link PlayerCaps} of the newest count, less the mobs that came after it.
 * Server thread.
 */
final class MobHeadroom {
    private static final int CATEGORY_COUNT = MobCategory.values().length;

    private final PlayerCaps caps;

    /** What came after the count: one player after the other, and for each the categories by their ordinals. */
    private final int[] added;

    /** A bit for each category that something was added in. The count alone answers for the others. */
    private int addedCategories;

    MobHeadroom(PlayerCaps caps) {
        this.caps = caps;
        this.added = new int[caps.players().size() * CATEGORY_COUNT];
    }

    /** Counts one more mob for every player near the chunk. */
    void add(MobCategory category, int chunkX, int chunkZ) {
        IntArrayList around = this.caps.playersAround(chunkX, chunkZ);
        if (around == null) {
            return;
        }

        this.addedCategories |= 1 << category.ordinal();
        for (int i = 0; i < around.size(); i++) {
            int player = around.getInt(i);
            if (this.caps.players().isNear(player, chunkX, chunkZ)) {
                this.added[player * CATEGORY_COUNT + category.ordinal()]++;
            }
        }
    }

    /** As vanilla: one player near the chunk who has room is enough. */
    boolean hasRoom(MobCategory category, int chunkX, int chunkZ) {
        if (!this.caps.hasRoom(category, chunkX, chunkZ)) {
            return false;
        }
        if ((this.addedCategories & 1 << category.ordinal()) == 0) {
            return true;
        }

        // Not null, because somebody has room here.
        IntArrayList around = this.caps.playersAround(chunkX, chunkZ);
        for (int i = 0; i < around.size(); i++) {
            int player = around.getInt(i);
            int count = this.caps.count(player, category)
                    + this.added[player * CATEGORY_COUNT + category.ordinal()];
            if (count < category.getMaxInstancesPerChunk() && this.caps.players().isNear(player, chunkX, chunkZ)) {
                return true;
            }
        }
        return false;
    }
}
