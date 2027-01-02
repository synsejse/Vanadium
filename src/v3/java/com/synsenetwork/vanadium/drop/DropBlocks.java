package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.terrain.BlockMethods;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * What the blocks are to an item or an experience orb, by block state id, so that a worker asks no block. Never
 * changes: all items of a level share it, and get another one when the tags are reloaded. Any thread.
 */
public final class DropBlocks {
    private static final int INERT = 1;
    private static final int SLOWS = 1 << 1;
    private static final int TALL = 1 << 2;
    private static final int FULL = 1 << 3;

    private static final AABB[] NO_BOXES = new AABB[0];

    private final byte[] flags;
    private final float[] frictions;

    /** Relative to the block's corner. None where the shape depends on more than the state, which isn't inert. */
    private final AABB[][] boxes;

    private DropBlocks(int states) {
        this.flags = new byte[states];
        this.frictions = new float[states];
        this.boxes = new AABB[states][];
    }

    /** Of all registered blocks, with the tags as they are. Server thread, once the data packs are loaded. */
    public static DropBlocks ofRegisteredBlocks() {
        DropBlocks blocks = new DropBlocks(Block.BLOCK_STATE_REGISTRY.size());
        // Most of the states share a few shapes.
        Map<VoxelShape, AABB[]> known = new IdentityHashMap<>();
        for (int id = 0; id < blocks.flags.length; id++) {
            BlockState state = Block.stateById(id);
            BlockMethods methods = BlockMethods.of(state.getBlock());
            boolean ignoresItems = methods.ignoresTouch() && methods.ignoresStep();
            boolean isFixed = !state.getBlock().hasDynamicShape();
            VoxelShape shape = isFixed ? state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                    : Shapes.empty();
            // Vanilla doesn't ask air, whatever its class.
            boolean isInert = isFixed && (ignoresItems || state.isAir()) && isOrdinary(state);
            blocks.flags[id] = (byte) ((isInert ? INERT : 0) | flags(state, shape));
            blocks.frictions[id] = state.getBlock().getFriction();
            blocks.boxes[id] = shape.isEmpty() ? NO_BOXES
                    : known.computeIfAbsent(shape, solid -> solid.toAabbs().toArray(AABB[]::new));
        }
        return blocks;
    }

    private static int flags(BlockState state, VoxelShape shape) {
        int flags = state.getBlock().getSpeedFactor() == 1.0F ? 0 : SLOWS;
        // Vanilla looks for the ground under these in a way of its own, also where a gate is open.
        boolean isTall = state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS)
                || state.getBlock() instanceof FenceGateBlock || !shape.isEmpty() && shape.bounds().maxY > 1.0;
        if (isTall) {
            flags |= TALL;
        }
        return shape == Shapes.block() ? flags | FULL : flags;
    }

    /** Whether the block is dry, and neither slows an item down, makes it bounce nor breaks its fall. */
    private static boolean isOrdinary(BlockState state) {
        Block block = state.getBlock();
        return state.getFluidState().isEmpty() && block.getSpeedFactor() == 1.0F
                && block.getBounceRestitution() == 0.0F && !state.is(BlockTags.FALL_DAMAGE_RESETTING);
    }

    /** Whether neither the block nor its fluid does anything to an item in it or on it but stop it. */
    boolean isInert(int stateId) {
        return (this.flags[stateId] & INERT) != 0;
    }

    /** Whether it slows down what moves above it, even without touching it. */
    boolean slows(int stateId) {
        return (this.flags[stateId] & SLOWS) != 0;
    }

    /** Whether it reaches into the block above, or vanilla treats it as if it did. */
    boolean isTall(int stateId) {
        return (this.flags[stateId] & TALL) != 0;
    }

    /** Whether it is a whole solid block, for which vanilla compares without tolerance. */
    boolean isFull(int stateId) {
        return (this.flags[stateId] & FULL) != 0;
    }

    float friction(int stateId) {
        return this.frictions[stateId];
    }

    /** What is solid in the block, relative to its corner. Callers don't change it. */
    AABB[] boxes(int stateId) {
        return this.boxes[stateId];
    }
}
