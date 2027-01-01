package com.synsenetwork.vanadium.player;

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
 * the player gets, and whether they would end up in a block. It only answers where the result is beyond doubt, which
 * is ordinary walking and jumping on and between full blocks, and leaves walls, steps, slabs and water to vanilla.
 *
 * <p>Keeps its buffers between calls: one per session, used by its turns.
 */
final class MoveSolver {
    /** Longer moves are left to vanilla, which refuses most of them. In blocks. */
    private static final double MAX_DISTANCE = 10.0;

    /**
     * Vanilla doesn't look at the outermost 1.0E-5 blocks of the box at the end of a move. This is less by more than
     * the coordinates round, so that no block is missed that vanilla finds.
     */
    private static final double TARGET_MARGIN = 9.9E-6;

    /** By block state id: those that can get another shape while the state stays, which captured terrain misses. */
    private final BitSet changingShapes;

    private final MotionSolver motion = new MotionSolver();
    private final TerrainView noted = this::section;

    /** Of the move that is being solved. */
    private @Nullable TerrainView terrain;
    private final List<TerrainSection> sections = new ArrayList<>();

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
        MoveResult obstacle = this.findObstacle(start.expandTowards(movement), target);
        if (obstacle != null) {
            return obstacle;
        }

        // Without a step height: where one would matter, something is in the way.
        return switch (this.motion.solve(this.noted, start, movement, 0.0F, false)) {
            case MotionResult.MissingTerrain _ -> MoveResult.Unsolved.MISSING_TERRAIN;
            case MotionResult.SweepTooLarge _ -> MoveResult.Unsolved.LEFT_TO_VANILLA;
            case MotionResult.Moved moved -> {
                Vec3 displacement = moved.displacement();
                if (moved.dependence() != ShapeDependence.NONE
                        || displacement.x != movement.x || displacement.z != movement.z) {
                    yield MoveResult.Unsolved.LEFT_TO_VANILLA;
                }
                yield new SolvedMove(base.life(), start, movement, displacement, to, target,
                        List.copyOf(this.sections));
            }
        };
    }

    /**
     * Looks at the blocks in the sweep and, as vanilla does, at those beside it, whose shapes may reach out of them.
     *
     * @return why there is no answer, or null if there may be one
     */
    private @Nullable MoveResult findObstacle(AABB sweep, AABB target) {
        int firstX = Mth.floor(sweep.minX) - 1;
        int firstY = Mth.floor(sweep.minY) - 1;
        int firstZ = Mth.floor(sweep.minZ) - 1;
        int lastX = Mth.floor(sweep.maxX) + 1;
        int lastY = Mth.floor(sweep.maxY) + 1;
        int lastZ = Mth.floor(sweep.maxZ) + 1;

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
     * piston may have had no shape when it was captured.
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
                    if (this.changingShapes.get(block.stateId()) || block.dependence() != ShapeDependence.NONE) {
                        return true;
                    }
                    if (!block.shape().isEmpty() && (block.shape().isLarge()
                            || target.intersects(x, y, z, x + 1.0, y + 1.0, z + 1.0))) {
                        return true;
                    }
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
