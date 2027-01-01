package com.synsenetwork.vanadium.mob;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What a sheep finds to eat, by block state id, so that a worker asks no block. {@link AnimalChores} looks at the live
 * block again before the sheep gets anything of it. Any thread.
 */
final class Pasture {
    private final boolean[] plants;
    private final boolean[] turf;

    /**
     * The table keeps both arrays.
     *
     * @param plants what a sheep eats when it stands in it
     * @param turf   what it eats from when it stands on it
     */
    Pasture(boolean[] plants, boolean[] turf) {
        this.plants = plants;
        this.turf = turf;
    }

    /** Of all registered blocks, with the tags as they are. Server thread, once the data packs are loaded. */
    static Pasture ofRegisteredBlocks() {
        int states = Block.BLOCK_STATE_REGISTRY.size();
        boolean[] plants = new boolean[states];
        boolean[] turf = new boolean[states];
        for (int id = 0; id < states; id++) {
            BlockState state = Block.stateById(id);
            plants[id] = state.is(BlockTags.EDIBLE_FOR_SHEEP);
            turf[id] = state.is(Blocks.GRASS_BLOCK);
        }
        return new Pasture(plants, turf);
    }

    /** Whether there is something to eat for a sheep with its feet in the one block and the other below it. */
    boolean feeds(int feetStateId, int belowStateId) {
        return this.plants[feetStateId] || this.turf[belowStateId];
    }
}
