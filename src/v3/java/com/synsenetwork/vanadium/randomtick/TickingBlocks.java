package com.synsenetwork.vanadium.randomtick;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Which block states have random ticks, of their own or of their fluid, so that a worker asks no block. Any thread. */
final class TickingBlocks {
    /** By block state id. */
    private final boolean[] ticking;

    /** The table keeps the array, which has an element per block state. */
    TickingBlocks(boolean[] ticking) {
        this.ticking = ticking;
    }

    /** Of all registered blocks. Once the registries are frozen. */
    static TickingBlocks ofRegisteredBlocks() {
        boolean[] ticking = new boolean[Block.BLOCK_STATE_REGISTRY.size()];
        for (int id = 0; id < ticking.length; id++) {
            BlockState state = Block.stateById(id);
            ticking[id] = state.isRandomlyTicking() || state.getFluidState().isRandomlyTicking();
        }
        return new TickingBlocks(ticking);
    }

    boolean isTicking(int stateId) {
        return this.ticking[stateId];
    }
}
