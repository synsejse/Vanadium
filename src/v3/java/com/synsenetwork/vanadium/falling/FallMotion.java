package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.drop.DropPose;
import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import static com.synsenetwork.vanadium.drop.DropMotion.MAX_SPEED;

/**
 * Gives a falling block one tick in free air, as {@code FallingBlockEntity.tick} does on the server. A tick in which
 * it would meet anything is left to vanilla as a whole. Changes nothing but its own buffers: one per worker.
 */
final class FallMotion {
    /** In blocks per tick. */
    private static final double GRAVITY = 0.04;

    /** What the air leaves of the block's speed, per tick. */
    private static final float AIR_DRAG = 0.98F;

    /** In ticks. Vanilla ends the fall in the tick after this. */
    static final int LIFETIME = 600;

    private enum Way {
        FREE,
        OBSTRUCTED,
        /** Some of its terrain isn't captured. */
        UNKNOWN
    }

    private final MotionSolver solver = new MotionSolver();
    private final int minY;
    private final int maxY;

    /**
     * @param minY the level's lowest block. There and below vanilla ends a fall early
     * @param maxY the level's highest block, above which the same goes
     */
    FallMotion(int minY, int maxY) {
        this.minY = minY;
        this.maxY = maxY;
    }

    /**
     * The block after one turn, {@linkplain FallState#handBack handed back} where it was if vanilla has to do this
     * tick, or null if it can't have its turn yet: terrain is missing, or the server thread has to let it go further.
     *
     * @param blocks the same for the whole turn, also if the tags are reloaded meanwhile
     * @param slot   the turn's, which is later than the block's last
     */
    @Nullable FallState advance(FallState fall, DropRange range, FallBlocks blocks, TerrainView terrain, long slot) {
        DropPose pose = fall.pose();
        Vec3 velocity = pose.velocity().add(0.0, -GRAVITY, 0.0);
        // Written so that NaN is handed back, too.
        if (fall.time() >= LIFETIME || !(velocity.lengthSqr() <= MAX_SPEED * MAX_SPEED)) {
            return fall.handBack();
        }
        Vec3 position = pose.position().add(velocity);
        int blockY = Mth.floor(position.y);
        if (blockY <= this.minY || blockY > this.maxY) {
            return fall.handBack();
        }

        AABB box = fall.size().box(pose.position());
        AABB swept = box.expandTowards(velocity);
        if (!range.covers(swept)) {
            return null;
        }
        Way way = this.solve(terrain, box, velocity);
        if (way == Way.FREE) {
            way = examine(terrain, blocks, swept);
        }
        if (way != Way.FREE) {
            return way == Way.UNKNOWN ? null : fall.handBack();
        }

        double fallen = velocity.y < 0.0 ? pose.fallDistance() - (float) velocity.y : pose.fallDistance();
        DropPose next = new DropPose(position, velocity.scale(AIR_DRAG), false, false, fallen);
        return new FallState(fall.size(), next, fall.time() + 1, slot, false);
    }

    /** Whether something solid is in the way, also if it reaches there from a block beside it. */
    private Way solve(TerrainView terrain, AABB box, Vec3 velocity) {
        MotionResult result = this.solver.solve(terrain, box, velocity, 0.0F, false);
        if (result instanceof MotionResult.MissingTerrain) {
            return Way.UNKNOWN;
        }
        if (!(result instanceof MotionResult.Moved moved) || moved.dependence() == ShapeDependence.ANY_ENTITY) {
            return Way.OBSTRUCTED;
        }
        Vec3 displacement = moved.displacement();
        boolean isWhole = displacement.x == velocity.x && displacement.y == velocity.y
                && displacement.z == velocity.z;
        return isWhole ? Way.FREE : Way.OBSTRUCTED;
    }

    /** Whether a block on the way does something without being solid, or the one below slows the fall down. */
    private static Way examine(TerrainView terrain, FallBlocks blocks, AABB swept) {
        int firstY = Mth.floor(swept.minY);
        int lastY = Mth.floor(swept.maxY);
        TerrainSection section = null;
        for (int x = Mth.floor(swept.minX); x <= Mth.floor(swept.maxX); x++) {
            for (int z = Mth.floor(swept.minZ); z <= Mth.floor(swept.maxZ); z++) {
                for (int y = firstY - 1; y <= lastY; y++) {
                    if (section == null || !contains(section, x, y, z)) {
                        section = terrain.section(SectionPos.blockToSectionCoord(x),
                                SectionPos.blockToSectionCoord(y), SectionPos.blockToSectionCoord(z));
                    }
                    if (section == null) {
                        return Way.UNKNOWN;
                    }
                    int stateId = section.stateId(x, y, z);
                    if (y < firstY ? blocks.slows(stateId) : !blocks.isPassable(stateId)) {
                        return Way.OBSTRUCTED;
                    }
                }
            }
        }
        return Way.FREE;
    }

    private static boolean contains(TerrainSection section, int x, int y, int z) {
        return section.sectionX() == SectionPos.blockToSectionCoord(x)
                && section.sectionY() == SectionPos.blockToSectionCoord(y)
                && section.sectionZ() == SectionPos.blockToSectionCoord(z);
    }
}
