package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.mixin.world.level.pathfinder.WalkNodeEvaluatorInvoker;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.util.IdentityHashMap;
import java.util.Map;

/** What vanilla's search for a path on land asks of a block, by block state id, so that a worker asks none. */
final class WalkTable {
    /** In {@link #boxes}: the two corners of a box, x, y and z of each. */
    static final int BOX_SIZE = 6;
    private static final int MAX_Y = 4;

    private static final double[] FULL_BLOCK = {0.0, 0.0, 0.0, 1.0, 1.0, 1.0};

    private final PathType[] types;
    private final double[][] boxes;
    private final boolean[] floatable;
    private final boolean[] solid;

    /** The table keeps the arrays; each has an element per block state. */
    WalkTable(PathType[] types, double[][] boxes, boolean[] floatable, boolean[] solid) {
        this.types = types;
        this.boxes = boxes;
        this.floatable = floatable;
        this.solid = solid;
    }

    /** Of all registered blocks, with the tags as they are. Server thread, once the data packs are loaded. */
    static WalkTable ofRegisteredBlocks() {
        int states = Block.BLOCK_STATE_REGISTRY.size();
        PathType[] types = new PathType[states];
        double[][] boxes = new double[states][];
        boolean[] floatable = new boolean[states];
        boolean[] solid = new boolean[states];
        Map<VoxelShape, double[]> known = new IdentityHashMap<>();
        for (int id = 0; id < states; id++) {
            BlockState state = Block.stateById(id);
            types[id] = WalkNodeEvaluatorInvoker.vanadium$pathType(new SingleBlock(state), BlockPos.ZERO);
            floatable[id] = state.getFluidState().is(FluidTags.ENTITY_FLOATABLE);
            solid[id] = !state.isAir() && !state.isPathfindable(PathComputationType.LAND);
            // A shape that depends on more than the state counts as a full block, which at most hides a way.
            boxes[id] = state.getBlock().hasDynamicShape() ? FULL_BLOCK : known.computeIfAbsent(
                    state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), WalkTable::boxesOf);
        }
        return new WalkTable(types, boxes, floatable, solid);
    }

    private static double[] boxesOf(VoxelShape shape) {
        DoubleArrayList boxes = new DoubleArrayList();
        shape.forAllBoxes((minX, minY, minZ, maxX, maxY, maxZ) -> {
            boxes.add(minX);
            boxes.add(minY);
            boxes.add(minZ);
            boxes.add(maxX);
            boxes.add(maxY);
            boxes.add(maxZ);
        });
        return boxes.toDoubleArray();
    }

    /** Vanilla's path type of the block alone, without those around it. */
    PathType type(int stateId) {
        return this.types[stateId];
    }

    /** The boxes that collide with an entity, relative to the block's corner. Callers must not change them. */
    double[] boxes(int stateId) {
        return this.boxes[stateId];
    }

    /** How high the block reaches from its lower face, or 0 if nothing collides with it. */
    double top(int stateId) {
        double top = 0.0;
        double[] boxes = this.boxes[stateId];
        for (int box = 0; box < boxes.length; box += BOX_SIZE) {
            top = Math.max(top, boxes[box + MAX_Y]);
        }
        return top;
    }

    /** Whether a villager swims in it. */
    boolean isFloatable(int stateId) {
        return this.floatable[stateId];
    }

    /** Whether it ends the search for the ground below an entity in the air. */
    boolean isSolid(int stateId) {
        return this.solid[stateId];
    }

    /** One block wherever one looks: vanilla's path type of a state needs a world to read it from. */
    private record SingleBlock(BlockState state) implements BlockGetter {
        @Override
        public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return this.state;
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return this.state.getFluidState();
        }

        @Override
        public int getHeight() {
            return 1;
        }

        @Override
        public int getMinY() {
            return 0;
        }
    }
}
