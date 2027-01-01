package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.BlockMethods;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;

/**
 * Which blocks hold an entity up in a simple way, and which do nothing to one that touches them or steps on them, by
 * block state id. It follows from the blocks' classes, not from tags, so that a mod's block that does something is
 * never taken for one that doesn't. Unchanging. Any thread.
 */
final class BlockResponses {
    /** In place of the top: only vanilla knows where such a block holds an entity. */
    static final float UNKNOWN_TOP = Float.NaN;

    private final float[] tops;
    private final boolean[] ignoresTouch;
    private final boolean[] ignoresStep;

    /** All by block state id. The table keeps the arrays. */
    BlockResponses(float[] tops, boolean[] ignoresTouch, boolean[] ignoresStep) {
        this.tops = tops;
        this.ignoresTouch = ignoresTouch;
        this.ignoresStep = ignoresStep;
    }

    /** Of all registered blocks. */
    static BlockResponses ofRegisteredBlocks() {
        int states = Block.BLOCK_STATE_REGISTRY.size();
        BlockResponses responses = new BlockResponses(new float[states], new boolean[states], new boolean[states]);
        for (int id = 0; id < states; id++) {
            BlockState state = Block.stateById(id);
            BlockMethods methods = BlockMethods.of(state.getBlock());
            boolean isFixed = methods.keepsShape() && !state.getBlock().hasDynamicShape();
            responses.tops[id] = isFixed ? top(state) : UNKNOWN_TOP;
            // Vanilla doesn't ask air, whatever its class.
            responses.ignoresTouch[id] = state.getFluidState().isEmpty() && (state.isAir() || methods.ignoresTouch());
            responses.ignoresStep[id] = methods.ignoresStep();
        }
        return responses;
    }

    private static float top(BlockState state) {
        VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (shape.isEmpty()) {
            return 0.0F;
        }
        List<AABB> boxes = shape.toAabbs();
        AABB box = boxes.getFirst();
        boolean wholeFloor = boxes.size() == 1 && box.minX == 0.0 && box.minY == 0.0 && box.minZ == 0.0
                && box.maxX == 1.0 && box.maxZ == 1.0;
        float top = (float) box.maxY;
        return wholeFloor && top <= 1.0F && top == box.maxY ? top : UNKNOWN_TOP;
    }

    /**
     * Up to where the block is solid over its whole area, from its lower face on: 1 for a full block, 0 if nothing
     * collides with it, {@link #UNKNOWN_TOP} for any other shape.
     */
    float top(int stateId) {
        return this.tops[stateId];
    }

    /** Whether neither the block nor its fluid does anything to an entity inside it. */
    boolean ignoresTouch(int stateId) {
        return this.ignoresTouch[stateId];
    }

    /** Whether the block does nothing when an entity stands on it. */
    boolean ignoresStep(int stateId) {
        return this.ignoresStep[stateId];
    }
}
