package com.synsenetwork.vanadium.fill;

import net.minecraft.core.BlockPos;

/** What a {@link FillRequest} needs of the live level and its sender, apart so that it can be tested without them. */
interface FillHost {
    /** At the start of a visit, as chunks can have gone since the last one. False if the level itself has gone. */
    boolean begin();

    /** Whether the terrain around a position is loaded. Asks for it if not, and never waits for it. */
    boolean prepare(BlockPos pos);

    /** Vanilla's edit of one position. Returns whether it counts as changed. */
    boolean place(BlockPos pos);

    /** How many placed blocks have to tell their neighbours. Fewer than have changed, as not every edit does so. */
    int placedCount();

    /** In the order of placing. */
    BlockPos placedAt(int index);

    /** Has the block that was placed there tell its neighbours. */
    void updateNeighbours(int index);

    /** @param changed vanilla's count, above 0 */
    void reportDone(int changed);

    void reportUnchanged();

    /** @param changed how many positions had changed by then, and stay changed */
    void reportCancelled(int changed, String reason);
}
