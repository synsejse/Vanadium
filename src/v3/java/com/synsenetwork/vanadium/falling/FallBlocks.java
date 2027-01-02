package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.terrain.BlockMethods;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Through which blocks a falling block gets as through air, by block state id, so that a worker asks no block. Never
 * changes: all falling blocks of a level share it, and get another one when the tags are reloaded. Any thread.
 */
final class FallBlocks {
    private final boolean[] passable;
    private final boolean[] slowing;

    private FallBlocks(int states) {
        this.passable = new boolean[states];
        this.slowing = new boolean[states];
    }

    /** Of all registered blocks, with the tags as they are. Server thread, once the data packs are loaded. */
    static FallBlocks ofRegisteredBlocks() {
        FallBlocks blocks = new FallBlocks(Block.BLOCK_STATE_REGISTRY.size());
        for (int id = 0; id < blocks.passable.length; id++) {
            BlockState state = Block.stateById(id);
            blocks.slowing[id] = state.getBlock().getSpeedFactor() != 1.0F;
            // Vanilla doesn't ask air, whatever its class.
            blocks.passable[id] = state.isAir() || !blocks.slowing[id] && isLikeAir(state);
        }
        return blocks;
    }

    /** Whether the block is dry, never solid, and does nothing to an entity in it. */
    private static boolean isLikeAir(BlockState state) {
        Block block = state.getBlock();
        BlockMethods methods = BlockMethods.of(block);
        return methods.keepsShape() && methods.ignoresTouch() && !block.hasDynamicShape()
                && state.getFluidState().isEmpty() && !state.is(BlockTags.FALL_DAMAGE_RESETTING)
                && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    boolean isPassable(int stateId) {
        return this.passable[stateId];
    }

    /** Whether it slows down what moves above it, even without touching it. */
    boolean slows(int stateId) {
        return this.slowing[stateId];
    }
}
