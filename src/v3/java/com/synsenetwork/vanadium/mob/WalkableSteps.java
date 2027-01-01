package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Tells which steps from block to block a body of some size can take: on the level, up with a jump, and down as far as
 * doesn't hurt. Everything that it touches on the way, or a little beside it, has to be {@linkplain GroundTable
 * supported}. Level ground takes a few lookups, and everything else the {@link MotionSolver}.
 *
 * <p>Keeps buffers between calls and, from {@link #begin} to {@link #end}, sections: one per worker, used by one
 * thread at a time.
 */
final class WalkableSteps implements TerrainView {
    /** How far a walking body steps down at most, in blocks. */
    static final int MAX_STEP_DOWN = 1;

    /** Heights and distances that differ less are the same, in blocks. */
    private static final double TOLERANCE = 1.0E-5;

    /**
     * How far beside its way a body may come, in blocks: where it turns before or after the middle of a block. Blocks
     * there may stop it but do nothing else to it.
     */
    private static final double MARGIN = 0.2;

    /** Vanilla's height of a block that a mob still tries to jump onto, in blocks. */
    private static final double MAX_JUMP_HEIGHT = 1.125;
    /** How much higher than that a body may get in a jump, in blocks. */
    private static final double JUMP_EXCESS = 0.25;

    /** So many sections along x and z, and half as many along y, each have a place of their own. */
    private static final int CACHE_WIDTH = 4;
    private static final int CACHED_SECTIONS = CACHE_WIDTH * CACHE_WIDTH * CACHE_WIDTH / 2;

    private final GroundTable ground;
    private final MotionSolver solver = new MotionSolver();

    /** What this reads, null outside of a use. */
    private @Nullable TerrainView terrain;

    /** Sections by {@link #cacheIndex}: asking a plan for each block costs more than everything else. */
    private final @Nullable TerrainSection[] sections = new TerrainSection[CACHED_SECTIONS];

    private boolean missing;

    WalkableSteps(GroundTable ground) {
        this.ground = ground;
    }

    /** Begins a use, which has to {@link #end} in the same turn. */
    void begin(TerrainView terrain) {
        this.terrain = terrain;
        this.missing = false;
    }

    /** Lets go of the terrain. */
    void end() {
        this.terrain = null;
        Arrays.fill(this.sections, null);
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        int index = cacheIndex(sectionX, sectionY, sectionZ);
        TerrainSection cached = this.sections[index];
        if (cached != null && cached.sectionX() == sectionX && cached.sectionY() == sectionY
                && cached.sectionZ() == sectionZ) {
            return cached;
        }
        if (this.terrain == null) {
            throw new IllegalStateException("terrain is only read between begin and end");
        }

        TerrainSection section = this.terrain.section(sectionX, sectionY, sectionZ);
        if (section != null) {
            this.sections[index] = section;
        }
        return section;
    }

    private static int cacheIndex(int sectionX, int sectionY, int sectionZ) {
        int mask = CACHE_WIDTH - 1;
        return ((sectionY & CACHE_WIDTH / 2 - 1) * CACHE_WIDTH + (sectionZ & mask)) * CACHE_WIDTH + (sectionX & mask);
    }

    /** Whether terrain was missing for an answer since {@link #begin}, which then says nothing. */
    boolean isMissing() {
        return this.missing;
    }

    static boolean isSame(double first, double second) {
        // False for NaN.
        return Math.abs(first - second) < TOLERANCE;
    }

    /**
     * Where a body's feet come to stand if it steps from the middle of one block to the middle of a neighbouring one,
     * or NaN if it can't or {@linkplain #isMissing terrain is missing}.
     *
     * @param fromX block coordinates, as {@code fromZ}
     * @param y     where its feet are
     * @param stepX -1, 0 or 1, as {@code stepZ}, and not both 0
     */
    double step(MobTraits traits, int fromX, double y, int fromZ, int stepX, int stepZ) {
        if (stepX == 0 || stepZ == 0) {
            return this.straightStep(traits, fromX, y, fromZ, stepX, stepZ);
        }

        // On a diagonal the body is also in the two blocks beside it, so all of them have to be level.
        if (!isSame(this.straightStep(traits, fromX, y, fromZ, 0, stepZ), y)
                || !isSame(this.straightStep(traits, fromX, y, fromZ, stepX, 0), y)) {
            return Double.NaN;
        }
        double end = this.straightStep(traits, fromX + stepX, y, fromZ, 0, stepZ);
        return isSame(end, y) ? end : Double.NaN;
    }

    private double straightStep(MobTraits traits, int fromX, double y, int fromZ, int stepX, int stepZ) {
        int toX = fromX + stepX;
        int toZ = fromZ + stepZ;
        if (this.isLevelGround(traits, toX, y, toZ)) {
            return y;
        }
        if (this.missing) {
            return Double.NaN;
        }

        AABB start = traits.box(new Vec3(fromX + 0.5, y, fromZ + 0.5));
        Vec3 across = new Vec3(stepX, 0.0, stepZ);
        Vec3 walked = this.move(start, across, traits.stepHeight());
        if (walked != null && isAcross(walked, across)) {
            return this.land(traits, start.move(walked), walked.y, toX, y, toZ);
        }
        if (this.missing) {
            return Double.NaN;
        }

        double jumpHeight = jumpHeight(traits);
        Vec3 risen = this.move(start, new Vec3(0.0, jumpHeight, 0.0), 0.0F);
        if (risen == null) {
            return Double.NaN;
        }
        AABB apex = start.move(risen);
        Vec3 jumped = this.move(apex, across, 0.0F);
        if (jumped == null || !isAcross(jumped, across)
                || !this.isSafe(raised(start, apex.maxY + JUMP_EXCESS), false)) {
            return Double.NaN;
        }

        double landing = this.land(traits, apex.move(jumped), risen.y + JUMP_EXCESS, toX, y, toZ);
        // The body only jumps where the next point is higher than it can step.
        return landing - y > traits.stepHeight() ? landing : Double.NaN;
    }

    /** The usual case without the solver: a full block to stand on, as high as here, and nothing above it. */
    private boolean isLevelGround(MobTraits traits, int blockX, double y, int blockZ) {
        int feetY = Mth.floor(y + TOLERANCE);
        if (traits.width() > 1.0F || !isSame(y, feetY)) {
            return false;
        }

        TerrainBlock below = GroundTable.block(this, blockX, feetY - 1, blockZ);
        if (below == null) {
            this.missing = true;
            return false;
        }
        if (below.shape() != CollisionShape.FULL_BLOCK || below.dependence() != ShapeDependence.NONE) {
            return false;
        }
        for (int blockY = feetY; blockY <= Mth.floor(y + traits.height() - TOLERANCE); blockY++) {
            TerrainBlock block = GroundTable.block(this, blockX, blockY, blockZ);
            if (block == null) {
                this.missing = true;
                return false;
            }
            if (!block.isCollisionFree()) {
                return false;
            }
        }
        return this.isSafe(traits.box(new Vec3(blockX + 0.5, y, blockZ + 0.5)), true);
    }

    /**
     * Lets a body down that has got to the middle of a block.
     *
     * @param above how far above {@code y} its feet can have been on the way, in blocks
     */
    private double land(MobTraits traits, AABB box, double above, int blockX, double y, int blockZ) {
        double depth = box.minY - y + MAX_STEP_DOWN + 2.0 * TOLERANCE;
        Vec3 fallen = this.move(box, new Vec3(0.0, -depth, 0.0), 0.0F);
        if (fallen == null || isSame(fallen.y, -depth)) {
            return Double.NaN;
        }

        double landing = box.minY + fallen.y;
        AABB landed = traits.box(new Vec3(blockX + 0.5, landing, blockZ + 0.5));
        double top = Math.max(landed.maxY, y + above + traits.height());
        return this.isSafe(raised(landed, top), true) ? landing : Double.NaN;
    }

    /** How far the box gets, or null if terrain is missing or only an entity's own code knows. */
    private @Nullable Vec3 move(AABB box, Vec3 displacement, float stepHeight) {
        MotionResult result = this.solver.solve(this, box, displacement, stepHeight, true);
        if (result instanceof MotionResult.MissingTerrain) {
            this.missing = true;
            return null;
        }
        return result instanceof MotionResult.Moved moved && moved.dependence() != ShapeDependence.ANY_ENTITY
                ? moved.displacement() : null;
    }

    private boolean isSafe(AABB box, boolean onGround) {
        GroundTable.Support support = this.ground.support(this, box.inflate(MARGIN, 0.0, MARGIN), onGround);
        this.missing |= support == GroundTable.Support.MISSING;
        return support == GroundTable.Support.SUPPORTED;
    }

    private static boolean isAcross(Vec3 moved, Vec3 across) {
        return isSame(moved.x, across.x) && isSame(moved.z, across.z);
    }

    private static AABB raised(AABB box, double maxY) {
        return new AABB(box.minX, box.minY, box.minZ, box.maxX, maxY, box.maxZ);
    }

    /** How high the body's jump gets it at least, in blocks. */
    private static double jumpHeight(MobTraits traits) {
        double power = traits.jumpPower();
        if (traits.gravity() <= 0.0) {
            return power > 0.0 ? MAX_JUMP_HEIGHT : 0.0;
        }
        return Math.min(MAX_JUMP_HEIGHT, power * power / (2.0 * traits.gravity()));
    }
}
