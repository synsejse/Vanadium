package com.synsenetwork.vanadium.furnace;

import org.jspecify.annotations.Nullable;

/** What {@link FurnaceMirrors} needs of a live level, so that it can be tested without one. Server thread. */
interface FurnaceHost {
    /** Of the recipes and fuels: another number, which is never 0, whenever they may have changed. */
    int version();

    /** Looks up what is in the furnace, or returns null if only vanilla can tell what comes of it. */
    @Nullable FurnaceSupplies find(FurnaceAccess live, FurnaceContents contents);

    /** Has the block show that the fire was lit or went out. */
    void showFire(FurnaceAccess live, boolean lit);

    /** Has the chunk saved, and comparators look at the furnace. */
    void noteChange(FurnaceAccess live);
}
