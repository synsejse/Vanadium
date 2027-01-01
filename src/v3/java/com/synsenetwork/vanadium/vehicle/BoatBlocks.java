package com.synsenetwork.vanadium.vehicle;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LilyPadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * What the blocks are to a boat, by block state id, so that a worker asks no block. Never changes: all boats of a level
 * share it. Any thread.
 */
final class BoatBlocks {
    private static final int SOURCE = 1;
    private static final int FALLING = 1 << 1;
    private static final int STOPS_FLOW = 1 << 2;
    private static final int OTHER_FLUID = 1 << 3;
    private static final int UNSUPPORTED = 1 << 4;

    private static final AABB[] NO_BOXES = new AABB[0];

    private final byte[] flags;
    private final float[] waterHeights;
    private final float[] frictions;

    /** Relative to the block's corner. Null where the shape depends on more than the state. */
    private final AABB[] @Nullable [] boxes;

    private BoatBlocks(int states) {
        this.flags = new byte[states];
        this.waterHeights = new float[states];
        this.frictions = new float[states];
        this.boxes = new AABB[states][];
    }

    /** Of all registered blocks, with the tags as they are. Server thread, once the data packs are loaded. */
    static BoatBlocks ofRegisteredBlocks() {
        BoatBlocks blocks = new BoatBlocks(Block.BLOCK_STATE_REGISTRY.size());
        // Most of the states share a few shapes.
        Map<VoxelShape, AABB[]> known = new IdentityHashMap<>();
        for (int id = 0; id < blocks.flags.length; id++) {
            BlockState state = Block.stateById(id);
            FluidState fluid = state.getFluidState();
            blocks.flags[id] = (byte) flags(state, fluid);
            blocks.waterHeights[id] = isWater(fluid.getType()) ? fluid.getOwnHeight() : 0.0F;
            blocks.frictions[id] = state.getBlock().getFriction();
            if (!state.getBlock().hasDynamicShape()) {
                VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                blocks.boxes[id] = shape.isEmpty() ? NO_BOXES
                        : known.computeIfAbsent(shape, solid -> solid.toAabbs().toArray(AABB[]::new));
            }
        }
        return blocks;
    }

    private static int flags(BlockState state, FluidState fluid) {
        int flags = isOrdinary(state) ? 0 : UNSUPPORTED;
        if (state.is(BlockTags.BLOCKS_FLUID_FLOW)) {
            flags |= STOPS_FLOW;
        }
        if (fluid.isEmpty()) {
            return flags;
        }
        if (!isWater(fluid.getType())) {
            return flags | OTHER_FLUID;
        }

        if (fluid.isSource()) {
            flags |= SOURCE;
        }
        return fluid.getValue(FlowingFluid.FALLING) ? flags | FALLING : flags;
    }

    private static boolean isWater(Fluid fluid) {
        return fluid == Fluids.WATER || fluid == Fluids.FLOWING_WATER;
    }

    /** Whether the block changes a boat's motion in no way but by its shape, its friction and its water. */
    private static boolean isOrdinary(BlockState state) {
        Block block = state.getBlock();
        if (block.getSpeedFactor() != 1.0F || block.getBounceRestitution() != 0.0F) {
            return false;
        }

        // A boat breaks lily pads, and cacti break boats, which vanilla finds out from the move that they stopped.
        boolean holdsFast = state.is(Blocks.COBWEB) || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.HONEY_BLOCK);
        return !holdsFast && !state.is(Blocks.BUBBLE_COLUMN) && !state.is(Blocks.CACTUS)
                && !(block instanceof LilyPadBlock);
    }

    /** Whether a turn can move a boat through and on the block. */
    boolean isSupported(int stateId) {
        return (this.flags[stateId] & (UNSUPPORTED | OTHER_FLUID)) == 0;
    }

    /** Up to where there is water if there is none above, from the block's lower face on. 0 without water. */
    float waterHeight(int stateId) {
        return this.waterHeights[stateId];
    }

    boolean isSource(int stateId) {
        return (this.flags[stateId] & SOURCE) != 0;
    }

    boolean isFalling(int stateId) {
        return (this.flags[stateId] & FALLING) != 0;
    }

    boolean hasOtherFluid(int stateId) {
        return (this.flags[stateId] & OTHER_FLUID) != 0;
    }

    /** Whether water beside the block isn't drawn to what is under it. */
    boolean stopsFlow(int stateId) {
        return (this.flags[stateId] & STOPS_FLOW) != 0;
    }

    float friction(int stateId) {
        return this.frictions[stateId];
    }

    /** What is solid in the block, relative to its corner, or null if only vanilla can say. Callers don't change it. */
    AABB @Nullable [] boxes(int stateId) {
        return this.boxes[stateId];
    }
}
