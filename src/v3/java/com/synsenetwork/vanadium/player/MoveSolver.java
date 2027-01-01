package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Answers for captured terrain what vanilla's {@code handlePlayerPositionChange} asks the blocks about a move: how far
 * the player gets, and whether they would end up in a block. It only answers where the result is beyond doubt: among
 * blocks whose shape is the same for everyone. Water, scaffolding and moving pistons are left to vanilla. So is a step
 * up that depends on whether the player stands on something, which only the live player knows. Where a block is in the
 * box at the end it finds how far the player gets, and vanilla looks whether they were in that block before.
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

    /** By block state id: those that can get another shape while the state stays, which captured terrain misses. */
    private final BitSet changingShapes;

    private final MotionSolver motion = new MotionSolver();
    private final TerrainView noted = this::section;

    /** Of the move that is being solved. */
    private @Nullable TerrainView terrain;
    private final List<TerrainSection> sections = new ArrayList<>();

    /** Whether no block that {@link #findObstacle} has looked at is in the box at the end. */
    private boolean targetFree;

    /** @param changingShapes nobody may change it any more */
    MoveSolver(BitSet changingShapes) {
        this.changingShapes = changingShapes;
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
        AABB target = base.dimensions().makeBoundingBox(to).deflate(TARGET_MARGIN);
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
                yield new SolvedMove(base.life(), start, movement, stepHeight, moved.displacement(), to,
                        this.targetFree ? target : null, List.copyOf(this.sections));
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
                    if (this.changingShapes.get(block.stateId()) || block.dependence() == ShapeDependence.ANY_ENTITY) {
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
