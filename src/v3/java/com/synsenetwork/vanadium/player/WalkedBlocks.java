package com.synsenetwork.vanadium.player;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.BitSet;

/**
 * What a {@link MoveSolver} has to know about blocks beyond their captured shapes, by block state id. Nobody changes
 * the sets any more. Any thread.
 *
 * @param changingShapes those that can get another shape while the state stays, which captured terrain misses
 * @param fluids         those with a fluid in them, also beside a shape of their own
 */
record WalkedBlocks(BitSet changingShapes, BitSet fluids) {
    /** Of all registered blocks. */
    static WalkedBlocks ofRegisteredBlocks() {
        int states = Block.BLOCK_STATE_REGISTRY.size();
        BitSet changingShapes = new BitSet(states);
        BitSet fluids = new BitSet(states);
        for (int id = 0; id < states; id++) {
            BlockState state = Block.stateById(id);
            changingShapes.set(id, state.getBlock().hasDynamicShape());
            fluids.set(id, !state.getFluidState().isEmpty());
        }
        return new WalkedBlocks(changingShapes, fluids);
    }
}
