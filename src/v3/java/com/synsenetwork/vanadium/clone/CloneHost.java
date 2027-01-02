package com.synsenetwork.vanadium.clone;

import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link CloneRequest} needs of the live level and its sender, apart so that it can be tested without them. All
 * positions are of the source, also where the block at the destination is meant.
 */
interface CloneHost {
    /** At the start of a visit, as chunks can have gone since the last one. False if the level itself has gone. */
    boolean begin();

    /**
     * Copies the whole source in one piece: blocks, block entities and scheduled ticks. Nothing reads the live source
     * after that.
     *
     * @return false if a part of it isn't loaded. Asks for that and never waits for it.
     */
    boolean capture();

    /** Of the copy. Null if the command's filter leaves the position out. */
    CloneOrder.@Nullable Kind kindOf(BlockPos pos);

    /** Whether the terrain around a position's destination is loaded. Asks for it if not, and never waits for it. */
    boolean prepare(BlockPos pos);

    /**
     * Replaces one block with what belongs to it, such as the items of a chest, and tells no other block. Called in
     * the order of placing.
     *
     * @return whether vanilla counts it as changed
     */
    boolean place(BlockPos pos);

    /** Lets a placed block react to its place and adapts the blocks beside it. Leaves out what has changed since. */
    void settle(BlockPos pos, CloneOrder order);

    /**
     * Has the block at a position tell its neighbours.
     *
     * @param index in the order of placing
     */
    void updateNeighbours(int index, BlockPos pos);

    /** How many scheduled ticks were copied. */
    int tickCount();

    /** Schedules one of them, if its chunk is loaded and its block is there. */
    void scheduleTick(int index);

    /** @param changed vanilla's count, above 0 */
    void reportDone(int changed);

    void reportUnchanged();

    /** @param changed how many positions had changed by then, and stay changed */
    void reportCancelled(int changed, String reason);
}
