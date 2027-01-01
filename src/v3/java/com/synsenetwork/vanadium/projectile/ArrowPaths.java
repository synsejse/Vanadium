package com.synsenetwork.vanadium.projectile;

import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Finds the first block in an arrow's way, with the arithmetic of vanilla's {@code BlockGetter.clip} for colliders, on
 * captured terrain. It knows the boxes of each block state, so that a worker asks no block. Never changes: all arrows
 * of a level share it. Any thread.
 */
final class ArrowPaths {
    /** Vanilla moves both ends of a path apart by this part of its length, to find the blocks at its ends. */
    private static final double OVERSHOOT = -1.0E-7;

    /** Vanilla lets shorter paths meet nothing, in square blocks. */
    private static final double MIN_LENGTH_SQUARED = 1.0E-7;

    /** An arrow is inside a block if it is there after this part of its path. */
    private static final double INSIDE_PART = 0.001;

    private static final AABB[] NO_BOXES = new AABB[0];

    /**
     * By block state id, relative to the block's corner. Null where vanilla has to look: the shape depends on the
     * place or the block entity, or another shape decides which side was hit, as in a hopper.
     */
    private final AABB[] @Nullable [] boxes;

    private ArrowPaths(AABB[] @Nullable [] boxes) {
        this.boxes = boxes;
    }

    /** Of all registered blocks. Server thread, once the registries are frozen. */
    static ArrowPaths ofRegisteredBlocks() {
        AABB[] @Nullable [] boxes = new AABB[Block.BLOCK_STATE_REGISTRY.size()][];
        // Most of the states share a few shapes.
        Map<VoxelShape, AABB[]> known = new IdentityHashMap<>();
        for (int id = 0; id < boxes.length; id++) {
            BlockState state = Block.stateById(id);
            if (state.getBlock().hasDynamicShape()) {
                continue;
            }

            VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (shape.isEmpty()) {
                boxes[id] = NO_BOXES;
            } else if (state.getInteractionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
                boxes[id] = known.computeIfAbsent(shape, solid -> solid.toAabbs().toArray(AABB[]::new));
            }
        }
        return new ArrowPaths(boxes);
    }

    /**
     * What vanilla's search would return in this terrain, a miss included. Null if the path comes to missing terrain,
     * which the view has been asked for then, or to a block that only vanilla can answer for.
     */
    @Nullable BlockHitResult trace(Vec3 from, Vec3 to, TerrainView terrain) {
        if (from.equals(to)) {
            return miss(from, to);
        }

        double endX = Mth.lerp(OVERSHOOT, to.x, from.x);
        double endY = Mth.lerp(OVERSHOOT, to.y, from.y);
        double endZ = Mth.lerp(OVERSHOOT, to.z, from.z);
        double startX = Mth.lerp(OVERSHOOT, from.x, to.x);
        double startY = Mth.lerp(OVERSHOOT, from.y, to.y);
        double startZ = Mth.lerp(OVERSHOOT, from.z, to.z);
        int blockX = Mth.floor(startX);
        int blockY = Mth.floor(startY);
        int blockZ = Mth.floor(startZ);

        // How far along the path the next border of a block is on each axis, and the one after it from there.
        double pathX = endX - startX;
        double pathY = endY - startY;
        double pathZ = endZ - startZ;
        int signX = Mth.sign(pathX);
        int signY = Mth.sign(pathY);
        int signZ = Mth.sign(pathZ);
        double stepX = signX == 0 ? Double.MAX_VALUE : signX / pathX;
        double stepY = signY == 0 ? Double.MAX_VALUE : signY / pathY;
        double stepZ = signZ == 0 ? Double.MAX_VALUE : signZ / pathZ;
        double nextX = stepX * (signX > 0 ? 1.0 - Mth.frac(startX) : Mth.frac(startX));
        double nextY = stepY * (signY > 0 ? 1.0 - Mth.frac(startY) : Mth.frac(startY));
        double nextZ = stepZ * (signZ > 0 ? 1.0 - Mth.frac(startZ) : Mth.frac(startZ));

        TerrainSection section = null;
        while (true) {
            int sectionX = SectionPos.blockToSectionCoord(blockX);
            int sectionY = SectionPos.blockToSectionCoord(blockY);
            int sectionZ = SectionPos.blockToSectionCoord(blockZ);
            if (section == null || section.sectionX() != sectionX || section.sectionY() != sectionY
                    || section.sectionZ() != sectionZ) {
                section = terrain.section(sectionX, sectionY, sectionZ);
                if (section == null) {
                    return null;
                }
            }

            TerrainBlock block = section.block(blockX, blockY, blockZ);
            AABB[] blockBoxes = this.boxes[block.stateId()];
            // An arrow stands on no fluid, but powder snow and modded blocks may ask for more.
            if (blockBoxes == null || block.dependence() == ShapeDependence.ANY_ENTITY) {
                return null;
            }
            if (blockBoxes.length > 0) {
                BlockHitResult hit = clip(blockBoxes, from, to, new BlockPos(blockX, blockY, blockZ));
                if (hit != null) {
                    return hit;
                }
            }

            if (nextX > 1.0 && nextY > 1.0 && nextZ > 1.0) {
                return miss(from, to);
            }
            // In vanilla's order where the path goes through an edge.
            if (nextX < nextY && nextX < nextZ) {
                blockX += signX;
                nextX += stepX;
            } else if (nextX >= nextY && nextY < nextZ) {
                blockY += signY;
                nextY += stepY;
            } else {
                blockZ += signZ;
                nextZ += stepZ;
            }
        }
    }

    /** {@code VoxelShape.clip} for a shape of these boxes. */
    private static @Nullable BlockHitResult clip(AABB[] boxes, Vec3 from, Vec3 to, BlockPos pos) {
        Vec3 path = to.subtract(from);
        if (path.lengthSqr() < MIN_LENGTH_SQUARED) {
            return null;
        }

        Vec3 start = from.add(path.scale(INSIDE_PART));
        for (AABB box : boxes) {
            if (box.contains(start.x - pos.getX(), start.y - pos.getY(), start.z - pos.getZ())) {
                Direction side = Direction.getApproximateNearest(path.x, path.y, path.z).getOpposite();
                return new BlockHitResult(start, side, pos, true);
            }
        }
        return AABB.clip(Arrays.asList(boxes), from, to, pos);
    }

    private static BlockHitResult miss(Vec3 from, Vec3 to) {
        Vec3 back = from.subtract(to);
        return BlockHitResult.miss(to, Direction.getApproximateNearest(back.x, back.y, back.z),
                BlockPos.containing(to));
    }
}
