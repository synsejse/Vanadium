package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Answers for captured terrain what vanilla's {@code handlePlayerPositionChange} asks the blocks about a move: how far
 * the player gets, and whether they would end up in a block. It only answers where the result is beyond doubt: among
 * blocks whose shape is the same for everyone. Water, scaffolding and moving pistons are left to vanilla. So is a step
 * up that depends on whether the player stands on something, which only the live player knows. Where a block is in the
 * box at the end it finds how far the player gets, and vanilla looks whether they were in that block before. Where the
 * end is free it also finds the block that holds the player there, and whether they are out of all fluids, which
 * vanilla would otherwise search for after the move.
 *
 * <p>Keeps its buffers between calls: one per session, used by its turns.
 */
final class MoveSolver {
    /** Longer moves are left to vanilla, which refuses most of them. In blocks. */
    private static final double MAX_DISTANCE = 10.0;

    /**
     * Vanilla doesn't look at the outermost 1.0E-5 blocks of the box at the end of a move. This is less by more than
     * the coordinates round and {@link CollisionShape#intersects} tolerates, so that no block is missed that vanilla
     * finds.
     */
    private static final double TARGET_MARGIN = 9.8E-6;

    /** How far below a standing player vanilla looks for the blocks to step up from, in blocks. */
    private static final double STEP_GROUND_DEPTH = 1.0E-5F;

    /** How far below a player {@code Entity.checkSupportingBlock} looks for what holds them, in blocks. */
    private static final double SUPPORT_DEPTH = 1.0E-6;

    /**
     * More than the coordinates round anywhere in a world, in blocks. A block that only holds the player within this is
     * in doubt: vanilla may see it or not.
     */
    private static final double ROUNDING = 2.0E-8;

    private final WalkedBlocks blocks;

    private final MotionSolver motion = new MotionSolver();
    private final TerrainView noted = this::section;

    /** Of the move that is being solved. */
    private @Nullable TerrainView terrain;
    private final List<TerrainSection> sections = new ArrayList<>();

    /** Whether no block that {@link #findObstacle} has looked at is in the box at the end. */
    private boolean targetFree;

    MoveSolver(WalkedBlocks blocks) {
        this.blocks = blocks;
    }

    /**
     * Reads the base's terrain only.
     *
     * @param from where the player is before the move
     * @param to   where they want to be
     */
    MoveResult solve(MoveBase base, Vec3 from, Vec3 to) {
        Vec3 movement = new Vec3(to.x - from.x, to.y - from.y, to.z - from.z);
        if (movement.lengthSqr() > MAX_DISTANCE * MAX_DISTANCE) {
            return MoveResult.Unsolved.LEFT_TO_VANILLA;
        }

        this.terrain = base.terrain();
        this.targetFree = true;
        try {
            return this.solve(base, from, to, movement);
        } finally {
            this.terrain = null;
            this.sections.clear();
        }
    }

    private MoveResult solve(MoveBase base, Vec3 from, Vec3 to, Vec3 movement) {
        AABB start = base.dimensions().makeBoundingBox(from);
        AABB end = base.dimensions().makeBoundingBox(to);
        AABB target = end.deflate(TARGET_MARGIN);
        AABB sweep = start.expandTowards(movement);
        MoveResult obstacle = this.findObstacle(sweep, target);
        if (obstacle != null) {
            return obstacle;
        }

        float stepHeight = base.stepHeight();
        MotionResult motion = this.motion.solve(this.noted, start, movement, 0.0F, false);
        if (stepHeight > 0.0F && motion instanceof MotionResult.Moved(Vec3 flat, _)
                && (flat.x != movement.x || flat.z != movement.z)) {
            obstacle = this.findObstacle(sweep.expandTowards(0.0, stepHeight, 0.0)
                    .expandTowards(0.0, -STEP_GROUND_DEPTH, 0.0), target);
            if (obstacle != null) {
                return obstacle;
            }

            // Who lands steps up in any case. Otherwise only who stands on something does, which also depends on their
            // ticks. Where nobody gets further by stepping, as against a wall, that doesn't matter.
            motion = this.motion.solve(this.noted, start, movement, stepHeight, true);
            boolean landed = movement.y < 0.0 && flat.y != movement.y;
            if (!landed && motion instanceof MotionResult.Moved(Vec3 standing, _) && !standing.equals(flat)) {
                return MoveResult.Unsolved.LEFT_TO_VANILLA;
            }
        }

        return switch (motion) {
            case MotionResult.MissingTerrain _ -> MoveResult.Unsolved.MISSING_TERRAIN;
            case MotionResult.SweepTooLarge _ -> MoveResult.Unsolved.LEFT_TO_VANILLA;
            case MotionResult.Moved moved -> {
                if (moved.dependence() != ShapeDependence.NONE) {
                    yield MoveResult.Unsolved.LEFT_TO_VANILLA;
                }
                // Vanilla sends whoever ends in a block back, and then what is at the end doesn't matter.
                Footing footing = this.targetFree ? this.findFooting(end, to) : null;
                boolean dry = this.targetFree && this.isDry(end);
                yield new SolvedMove(base.life(), start, movement, stepHeight, moved.displacement(), to,
                        this.targetFree ? target : null, end, footing, dry, List.copyOf(this.sections));
            }
        };
    }

    /**
     * Looks at the blocks in the sweep and, as vanilla does, at those beside it, whose shapes may reach out of them.
     * Also notes whether one is in the target.
     *
     * @param target the box at the end, which the sweep contains
     * @return why there is no answer, or null if there may be one
     */
    private @Nullable MoveResult findObstacle(AABB sweep, AABB target) {
        int firstX = Mth.floor(sweep.minX - CollisionShape.TOLERANCE) - 1;
        int firstY = Mth.floor(sweep.minY - CollisionShape.TOLERANCE) - 1;
        int firstZ = Mth.floor(sweep.minZ - CollisionShape.TOLERANCE) - 1;
        int lastX = Mth.floor(sweep.maxX + CollisionShape.TOLERANCE) + 1;
        int lastY = Mth.floor(sweep.maxY + CollisionShape.TOLERANCE) + 1;
        int lastZ = Mth.floor(sweep.maxZ + CollisionShape.TOLERANCE) + 1;

        boolean missing = false;
        for (int sectionX = SectionPos.blockToSectionCoord(firstX);
                sectionX <= SectionPos.blockToSectionCoord(lastX); sectionX++) {
            for (int sectionY = SectionPos.blockToSectionCoord(firstY);
                    sectionY <= SectionPos.blockToSectionCoord(lastY); sectionY++) {
                for (int sectionZ = SectionPos.blockToSectionCoord(firstZ);
                        sectionZ <= SectionPos.blockToSectionCoord(lastZ); sectionZ++) {
                    TerrainSection section = this.section(sectionX, sectionY, sectionZ);
                    if (section == null) {
                        // Goes on, so that all of them are asked for at once.
                        missing = true;
                    } else if (this.hasObstacle(section, target, firstX, firstY, firstZ, lastX, lastY, lastZ)) {
                        return MoveResult.Unsolved.LEFT_TO_VANILLA;
                    }
                }
            }
        }
        return missing ? MoveResult.Unsolved.MISSING_TERRAIN : null;
    }

    /**
     * Looks at the part of a range of blocks that lies in the section, also where that is free of collisions: a moving
     * piston may have had no shape when it was captured. A fluid only matters in the sweep itself, where
     * {@link MotionSolver} reports it: no fluid's surface reaches out of its block.
     */
    private boolean hasObstacle(TerrainSection section, AABB target, int firstX, int firstY, int firstZ,
                                int lastX, int lastY, int lastZ) {
        int minX = SectionPos.sectionToBlockCoord(section.sectionX());
        int minY = SectionPos.sectionToBlockCoord(section.sectionY());
        int minZ = SectionPos.sectionToBlockCoord(section.sectionZ());
        int endX = Math.min(lastX, minX + SectionPos.SECTION_MAX_INDEX);
        int endY = Math.min(lastY, minY + SectionPos.SECTION_MAX_INDEX);
        int endZ = Math.min(lastZ, minZ + SectionPos.SECTION_MAX_INDEX);
        for (int y = Math.max(firstY, minY); y <= endY; y++) {
            for (int z = Math.max(firstZ, minZ); z <= endZ; z++) {
                for (int x = Math.max(firstX, minX); x <= endX; x++) {
                    TerrainBlock block = section.block(x, y, z);
                    if (this.blocks.changingShapes().get(block.stateId())
                            || block.dependence() == ShapeDependence.ANY_ENTITY) {
                        return true;
                    }
                    this.targetFree = this.targetFree && !block.shape().intersects(
                            target.minX - x, target.minY - y, target.minZ - z,
                            target.maxX - x, target.maxY - y, target.maxZ - z);
                }
            }
        }
        return false;
    }

    /**
     * Finds the block that vanilla's {@code findSupportingBlock} does: of all that reach into the area below the feet
     * the one whose middle is nearest to the player. Null if that is in doubt or terrain is missing.
     */
    private @Nullable Footing findFooting(AABB end, Vec3 position) {
        AABB area = new AABB(end.minX, end.minY - SUPPORT_DEPTH, end.minZ, end.maxX, end.minY, end.maxZ);
        int firstX = Mth.floor(area.minX - CollisionShape.TOLERANCE) - 1;
        int firstY = Mth.floor(area.minY - CollisionShape.TOLERANCE) - 1;
        int firstZ = Mth.floor(area.minZ - CollisionShape.TOLERANCE) - 1;
        int lastX = Mth.floor(area.maxX + CollisionShape.TOLERANCE) + 1;
        int lastY = Mth.floor(area.maxY + CollisionShape.TOLERANCE) + 1;
        int lastZ = Mth.floor(area.maxZ + CollisionShape.TOLERANCE) + 1;

        BlockPos support = null;
        double supportDistance = Double.MAX_VALUE;
        double doubtfulDistance = Double.MAX_VALUE;
        for (int y = firstY; y <= lastY; y++) {
            for (int z = firstZ; z <= lastZ; z++) {
                for (int x = firstX; x <= lastX; x++) {
                    TerrainBlock block = this.block(x, y, z);
                    if (block == null || this.blocks.changingShapes().get(block.stateId())) {
                        return null;
                    }

                    // Vanilla only asks a block beside the area if its shape reaches out of it, and none at an edge.
                    int sides = (x == firstX || x == lastX ? 1 : 0) + (y == firstY || y == lastY ? 1 : 0)
                            + (z == firstZ || z == lastZ ? 1 : 0);
                    if (sides > 1 || sides == 1 && !block.shape().isLarge()) {
                        continue;
                    }
                    if (block.dependence() != ShapeDependence.NONE) {
                        return null;
                    }
                    if (!reaches(block.shape(), x, y, z, area, ROUNDING)) {
                        continue;
                    }

                    BlockPos pos = new BlockPos(x, y, z);
                    double distance = pos.distToCenterSqr(position);
                    if (!reaches(block.shape(), x, y, z, area, -ROUNDING)) {
                        doubtfulDistance = Math.min(doubtfulDistance, distance);
                    } else if (distance < supportDistance
                            || distance == supportDistance && (support == null || support.compareTo(pos) < 0)) {
                        support = pos;
                        supportDistance = distance;
                    }
                }
            }
        }

        // One further away than the support doesn't matter, such as the floor below a wall that the player touches.
        boolean inDoubt = doubtfulDistance != Double.MAX_VALUE && doubtfulDistance <= supportDistance;
        return inDoubt ? null : new Footing(area, Optional.ofNullable(support));
    }

    /** @param margin by how much the area is larger on each side, in blocks. Negative if it is smaller */
    private static boolean reaches(CollisionShape shape, int x, int y, int z, AABB area, double margin) {
        return shape.intersects(area.minX - x - margin, area.minY - y - margin, area.minZ - z - margin,
                area.maxX - x + margin, area.maxY - y + margin, area.maxZ - z + margin);
    }

    /** Whether no block that the box touches has a fluid in it, at whatever height. False if terrain is missing. */
    private boolean isDry(AABB box) {
        int lastX = Mth.floor(box.maxX);
        int lastY = Mth.floor(box.maxY);
        int lastZ = Mth.floor(box.maxZ);
        for (int y = Mth.floor(box.minY); y <= lastY; y++) {
            for (int z = Mth.floor(box.minZ); z <= lastZ; z++) {
                for (int x = Mth.floor(box.minX); x <= lastX; x++) {
                    TerrainBlock block = this.block(x, y, z);
                    if (block == null || this.blocks.fluids().get(block.stateId())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private @Nullable TerrainBlock block(int x, int y, int z) {
        TerrainSection section = this.section(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                SectionPos.blockToSectionCoord(z));
        return section == null ? null : section.block(x, y, z);
    }

    /** Notes each section that it hands out, and reads it once per move. */
    private @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        for (int i = 0; i < this.sections.size(); i++) {
            TerrainSection known = this.sections.get(i);
            if (known.sectionX() == sectionX && known.sectionY() == sectionY && known.sectionZ() == sectionZ) {
                return known;
            }
        }

        TerrainSection section = this.terrain == null ? null : this.terrain.section(sectionX, sectionY, sectionZ);
        if (section != null) {
            this.sections.add(section);
        }
        return section;
    }
}
