package com.synsenetwork.vanadium.mob;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Which blocks a {@link MobMotion} can move a body on and through, by block state id, so that a worker asks no block.
 * The others do something to what touches them that only vanilla knows: fluids, ladders, blocks that hurt or hold fast,
 * and those that slow down or bounce. Any thread.
 */
final class GroundTable {
    /** In place of the friction. No block has so little. */
    private static final float UNSUPPORTED = 0.0F;

    private final float[] friction;

    /** @param friction by block state id, 0 for what isn't supported; the table keeps it */
    GroundTable(float[] friction) {
        this.friction = friction;
    }

    /** Of all registered blocks, with the tags as they are. Server thread, once the data packs are loaded. */
    static GroundTable ofRegisteredBlocks() {
        float[] friction = new float[Block.BLOCK_STATE_REGISTRY.size()];
        for (int id = 0; id < friction.length; id++) {
            BlockState state = Block.stateById(id);
            friction[id] = isOrdinary(state) ? state.getBlock().getFriction() : UNSUPPORTED;
        }
        return new GroundTable(friction);
    }

    private static boolean isOrdinary(BlockState state) {
        Block block = state.getBlock();
        if (!state.getFluidState().isEmpty() || block.getSpeedFactor() != 1.0F || block.getJumpFactor() != 1.0F
                || block.getBounceRestitution() != 0.0F) {
            return false;
        }

        // An open trapdoor over a ladder is climbed too. Crystal blocks chime under every step.
        if (state.is(BlockTags.CLIMBABLE) || block instanceof TrapDoorBlock
                || state.is(BlockTags.CRYSTAL_SOUND_BLOCKS)) {
            return false;
        }

        boolean holdsFast = state.is(Blocks.COBWEB) || state.is(Blocks.POWDER_SNOW)
                || state.is(Blocks.SWEET_BERRY_BUSH);
        boolean hurts = state.is(BlockTags.FIRE) || state.is(BlockTags.CAMPFIRES) || state.is(Blocks.CACTUS)
                || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.WITHER_ROSE) || state.is(Blocks.POINTED_DRIPSTONE);
        return !holdsFast && !hurts;
    }

    boolean isSupported(int stateId) {
        return this.friction[stateId] != UNSUPPORTED;
    }

    /** Vanilla's friction of a supported block: 0.6 for most, more for ice. */
    float friction(int stateId) {
        return this.friction[stateId];
    }
}
