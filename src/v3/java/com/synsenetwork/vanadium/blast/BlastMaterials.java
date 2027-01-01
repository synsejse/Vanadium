package com.synsenetwork.vanadium.blast;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** What each block state takes from a ray of a blast, so that a worker asks no block. Any thread. */
final class BlastMaterials {
    /** What vanilla adds to each resistance, and how much of the sum a step of a ray loses. */
    private static final float BASE_RESISTANCE = 0.3F;
    private static final float LOSS_PER_RESISTANCE = 0.3F;

    /** By block state id. */
    private final float[] losses;

    private BlastMaterials(float[] losses) {
        this.losses = losses;
    }

    /** Of all registered blocks. Once the registries are frozen. */
    static BlastMaterials ofRegisteredBlocks() {
        float[] losses = new float[Block.BLOCK_STATE_REGISTRY.size()];
        for (int id = 0; id < losses.length; id++) {
            BlockState state = Block.stateById(id);
            if (!state.isAir() || !state.getFluidState().isEmpty()) {
                float resistance = Math.max(state.getBlock().getExplosionResistance(),
                        state.getFluidState().getExplosionResistance());
                losses[id] = (resistance + BASE_RESISTANCE) * LOSS_PER_RESISTANCE;
            }
        }
        return new BlastMaterials(losses);
    }

    /** What a ray loses at each step inside the block, beside what any step costs. 0 for air. */
    float loss(int stateId) {
        return this.losses[stateId];
    }
}
