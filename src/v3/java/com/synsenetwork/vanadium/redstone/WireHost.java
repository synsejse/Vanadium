package com.synsenetwork.vanadium.redstone;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;

/** What {@link RedstoneTurns} needs of a live level, so that it can be tested without one. Server thread. */
interface WireHost {
    /** Only to be read where {@link #isLoaded} says so: a live level would wait for the chunk. */
    BlockGetter blocks();

    /** The power that reaches a position from everything but dust, as a wire there would get it. */
    int blockSignal(BlockPos pos);

    boolean isLoaded(int chunkX, int chunkZ);

    /**
     * Has a chunk and the eight around it loaded in the background, and kept for long enough to finish what waits for
     * them. Asking again keeps them for as long as the first time.
     *
     * @param chunk packed position
     */
    void request(long chunk);

    /**
     * So that the chunk's next save comes. Does nothing if it isn't loaded.
     *
     * @param chunk packed position
     */
    void markUnsaved(long chunk);

    /**
     * Gives all wires of the circuit their new power and then tells each block around them once.
     *
     * @param powers by the circuit's index
     */
    void install(WireCircuit circuit, int[] powers);

    /**
     * Lets Minecraft update the wire, and every other one that it gets to from there. It waits for chunks that are
     * missing, so this is only for the end of the level.
     */
    void handBack(BlockPos pos);
}
