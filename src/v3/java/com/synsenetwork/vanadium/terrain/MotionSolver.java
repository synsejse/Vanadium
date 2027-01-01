package com.synsenetwork.vanadium.terrain;

import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.floats.FloatArrays;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Moves a box through captured terrain as vanilla's {@code Entity.collide} moves an entity among blocks: along y first,
 * then along the longer horizontal axis, and up a step where that gets it further. Other entities and the world border
 * are not part of it.
 *
 * <p>Keeps its buffers between calls: one per worker, used by one thread at a time.
 */
public final class MotionSolver {
    /**
     * How many blocks one sweep may look at, which bounds the time of a call. A player falling at terminal velocity
     * sweeps about a hundred.
     */
    public static final int MAX_SWEPT_BLOCKS = 65_536;

    /** Beyond vanilla's world limit of 30,000,000 blocks, and far from where block coordinates overflow. */
    private static final double MAX_COORDINATE = 1 << 25;

    /** How far below a standing box vanilla looks for the blocks to step up from, in blocks. */
    private static final double STEP_GROUND_DEPTH = 1.0E-5F;

    private static final int X = Direction.Axis.X.ordinal();
    private static final int Y = Direction.Axis.Y.ordinal();
    private static final int Z = Direction.Axis.Z.ordinal();

    /** The sections around the sweep, by x, then y, then z. */
    private @Nullable TerrainSection[] sections = new TerrainSection[8];

    /** The shapes in the sweep in vanilla's order, which decides between distances within the tolerance. */
    private CollisionShape[] colliders = new CollisionShape[16];

    /** The colliders' block coordinates: x, y and z of each. */
    private int[] origins = new int[3 * 16];
    private int colliderCount;
    private ShapeDependence dependence = ShapeDependence.NONE;

    /** The box while it is moved, by axis. */
    private final double[] min = new double[3];
    private final double[] max = new double[3];

    private final FloatArrayList stepHeights = new FloatArrayList();

    /**
     * Finds how far a box gets. Reads {@code terrain} only, and each section at most once per sweep: one for the
     * motion, and a second where the box may step up.
     *
     * @param stepHeight the most it steps up, in blocks; 0 for never
     * @param onGround   whether it stands on something, from where it can step up without falling first
     */
    public MotionResult solve(TerrainView terrain, AABB box, Vec3 displacement, float stepHeight, boolean onGround) {
        checkInput(box, displacement, stepHeight);
        this.dependence = ShapeDependence.NONE;
        if (displacement.lengthSqr() == 0.0) {
            return new MotionResult.Moved(displacement, this.dependence);
        }

        MotionResult obstacle = this.collectColliders(terrain, box.expandTowards(displacement));
        if (obstacle != null) {
            return obstacle;
        }
        Vec3 moved = this.clip(box, displacement);

        boolean landed = displacement.y < 0.0 && moved.y != displacement.y;
        boolean blocked = moved.x != displacement.x || moved.z != displacement.z;
        if (stepHeight == 0.0F || !blocked || !landed && !onGround) {
            return new MotionResult.Moved(moved, this.dependence);
        }

        AABB grounded = landed ? box.move(0.0, moved.y, 0.0) : box;
        AABB stepSweep = grounded.expandTowards(displacement.x, stepHeight, displacement.z);
        if (!landed) {
            stepSweep = stepSweep.expandTowards(0.0, -STEP_GROUND_DEPTH, 0.0);
        }
        obstacle = this.collectColliders(terrain, stepSweep);
        if (obstacle != null) {
            return obstacle;
        }
        return new MotionResult.Moved(this.stepUp(box, grounded, displacement, moved, stepHeight), this.dependence);
    }

    private static void checkInput(AABB box, Vec3 displacement, float stepHeight) {
        // Written so that NaN fails too.
        boolean boxInWorld = box.minX >= -MAX_COORDINATE && box.maxX <= MAX_COORDINATE
                && box.minY >= -MAX_COORDINATE && box.maxY <= MAX_COORDINATE
                && box.minZ >= -MAX_COORDINATE && box.maxZ <= MAX_COORDINATE;
        if (!boxInWorld) {
            throw new IllegalArgumentException("Box out of the world: " + box);
        }
        if (!Double.isFinite(displacement.x) || !Double.isFinite(displacement.y) || !Double.isFinite(displacement.z)) {
            throw new IllegalArgumentException("Displacement is not finite: " + displacement);
        }
        if (!(stepHeight >= 0.0F && stepHeight < Float.POSITIVE_INFINITY)) {
            throw new IllegalArgumentException("Step height must be finite and not negative: " + stepHeight);
        }
    }

    /**
     * Collects the shapes in {@code sweep}, from the blocks that vanilla's {@code BlockCollisions} looks at: those in
     * it and, for shapes that reach out of their block, one more on each side.
     *
     * @return why that isn't possible, or {@code null} if it was
     */
    private @Nullable MotionResult collectColliders(TerrainView terrain, AABB sweep) {
        this.colliderCount = 0;
        // Include both the rounding margin and the extra block on each side in the budget. Keep the bounds as
        // doubles until a very large displacement has been refused, before it could overflow a block coordinate.
        double minX = Math.floor(sweep.minX - CollisionShape.TOLERANCE) - 1;
        double minY = Math.floor(sweep.minY - CollisionShape.TOLERANCE) - 1;
        double minZ = Math.floor(sweep.minZ - CollisionShape.TOLERANCE) - 1;
        double maxX = Math.floor(sweep.maxX + CollisionShape.TOLERANCE) + 1;
        double maxY = Math.floor(sweep.maxY + CollisionShape.TOLERANCE) + 1;
        double maxZ = Math.floor(sweep.maxZ + CollisionShape.TOLERANCE) + 1;
        double blocks = (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
        if (blocks > MAX_SWEPT_BLOCKS) {
            return new MotionResult.SweepTooLarge(blocks);
        }

        int firstX = (int) minX;
        int firstY = (int) minY;
        int firstZ = (int) minZ;
        int lastX = (int) maxX;
        int lastY = (int) maxY;
        int lastZ = (int) maxZ;
        List<SectionPos> missing = this.readSections(terrain, firstX, firstY, firstZ, lastX, lastY, lastZ);
        if (missing != null) {
            return new MotionResult.MissingTerrain(List.copyOf(missing));
        }

        int sectionsY = SectionPos.blockToSectionCoord(lastY) - SectionPos.blockToSectionCoord(firstY) + 1;
        int sectionsZ = SectionPos.blockToSectionCoord(lastZ) - SectionPos.blockToSectionCoord(firstZ) + 1;
        for (int z = firstZ; z <= lastZ; z++) {
            int indexZ = SectionPos.blockToSectionCoord(z) - SectionPos.blockToSectionCoord(firstZ);
            for (int y = firstY; y <= lastY; y++) {
                int indexY = SectionPos.blockToSectionCoord(y) - SectionPos.blockToSectionCoord(firstY);
                int outerYZ = (y == firstY || y == lastY ? 1 : 0) + (z == firstZ || z == lastZ ? 1 : 0);
                for (int x = firstX; x <= lastX; x++) {
                    boolean outerX = x == firstX || x == lastX;
                    if (outerX && outerYZ == 2) {
                        continue;
                    }

                    int indexX = SectionPos.blockToSectionCoord(x) - SectionPos.blockToSectionCoord(firstX);
                    TerrainSection section = this.sections[(indexX * sectionsY + indexY) * sectionsZ + indexZ];
                    // The blocks beside the sweep are most of them, and matter only where a shape reaches out of one.
                    if (section.isCollisionFree() || outerYZ > 0 && !section.hasLargeShapes()) {
                        // On to the section's last block.
                        x |= SectionPos.SECTION_MASK;
                        continue;
                    }
                    if (outerX && !section.hasLargeShapes()) {
                        continue;
                    }

                    this.addCollider(section.block(x, y, z), x, y, z, sweep, outerX || outerYZ > 0);
                }
            }
        }
        return null;
    }

    /**
     * Reads the sections of a range of blocks, without those that have only a corner of it: no shape reaches that far.
     *
     * @return those that are missing, or {@code null} if none is
     */
    private @Nullable List<SectionPos> readSections(TerrainView terrain, int firstX, int firstY, int firstZ,
                                                    int lastX, int lastY, int lastZ) {
        int lastSectionX = SectionPos.blockToSectionCoord(lastX);
        int lastSectionY = SectionPos.blockToSectionCoord(lastY);
        int lastSectionZ = SectionPos.blockToSectionCoord(lastZ);
        int count = (lastSectionX - SectionPos.blockToSectionCoord(firstX) + 1)
                * (lastSectionY - SectionPos.blockToSectionCoord(firstY) + 1)
                * (lastSectionZ - SectionPos.blockToSectionCoord(firstZ) + 1);
        if (this.sections.length < count) {
            this.sections = new TerrainSection[count];
        }

        List<SectionPos> missing = null;
        int index = 0;
        for (int x = SectionPos.blockToSectionCoord(firstX); x <= lastSectionX; x++) {
            for (int y = SectionPos.blockToSectionCoord(firstY); y <= lastSectionY; y++) {
                for (int z = SectionPos.blockToSectionCoord(firstZ); z <= lastSectionZ; z++) {
                    boolean cornerOnly = hasOnlyOuterBlock(x, firstX, lastX) && hasOnlyOuterBlock(y, firstY, lastY)
                            && hasOnlyOuterBlock(z, firstZ, lastZ);
                    TerrainSection section = cornerOnly ? null : terrain.section(x, y, z);
                    this.sections[index++] = section;
                    if (section == null && !cornerOnly) {
                        if (missing == null) {
                            missing = new ArrayList<>();
                        }
                        missing.add(SectionPos.of(x, y, z));
                    }
                }
            }
        }
        return missing;
    }

    /** Whether a section has nothing of a range of at least three blocks but its first or its last, along one axis. */
    private static boolean hasOnlyOuterBlock(int section, int first, int last) {
        return SectionPos.sectionToBlockCoord(section, SectionPos.SECTION_MASK) == first
                || SectionPos.sectionToBlockCoord(section) == last;
    }

    /**
     * @param outer whether the block is beside the sweep, where only a large shape reaches into it and the block's
     *              dependence doesn't count
     */
    private void addCollider(TerrainBlock block, int x, int y, int z, AABB sweep, boolean outer) {
        CollisionShape shape = block.shape();
        if (outer && !shape.isLarge()) {
            return;
        }

        if (!outer && block.dependence().compareTo(this.dependence) > 0
                && sweep.intersects(x, y, z, x + 1.0, y + 1.0, z + 1.0)) {
            this.dependence = block.dependence();
        }

        if (shape.isEmpty()
                || !shape.intersects(sweep.minX - x, sweep.minY - y, sweep.minZ - z,
                        sweep.maxX - x, sweep.maxY - y, sweep.maxZ - z)) {
            return;
        }

        if (this.colliderCount == this.colliders.length) {
            this.colliders = Arrays.copyOf(this.colliders, 2 * this.colliderCount);
            this.origins = Arrays.copyOf(this.origins, 3 * this.colliders.length);
        }
        this.colliders[this.colliderCount] = shape;
        this.origins[3 * this.colliderCount + X] = x;
        this.origins[3 * this.colliderCount + Y] = y;
        this.origins[3 * this.colliderCount + Z] = z;
        this.colliderCount++;
    }

    /** How far {@code box} gets among the collected shapes, one axis after the other. */
    private Vec3 clip(AABB box, Vec3 displacement) {
        if (this.colliderCount == 0) {
            return displacement;
        }

        this.min[X] = box.minX;
        this.min[Y] = box.minY;
        this.min[Z] = box.minZ;
        this.max[X] = box.maxX;
        this.max[Y] = box.maxY;
        this.max[Z] = box.maxZ;

        double movedY = this.clipAxis(Y, displacement.y);
        if (Math.abs(displacement.x) < Math.abs(displacement.z)) {
            double movedZ = this.clipAxis(Z, displacement.z);
            return new Vec3(this.clipAxis(X, displacement.x), movedY, movedZ);
        }
        double movedX = this.clipAxis(X, displacement.x);
        return new Vec3(movedX, movedY, this.clipAxis(Z, displacement.z));
    }

    /** Moves the box along an axis as far as the collected shapes let it, and returns how far that is. */
    private double clipAxis(int axis, double distance) {
        if (distance == 0.0) {
            return 0.0;
        }

        for (int collider = 0; collider < this.colliderCount; collider++) {
            if (Math.abs(distance) < CollisionShape.TOLERANCE) {
                return 0.0;
            }
            distance = this.colliders[collider].clip(axis, this.origins, 3 * collider, this.min, this.max, distance);
        }
        this.min[axis] += distance;
        this.max[axis] += distance;
        return distance;
    }

    /**
     * Tries the heights of the collected shapes, from the lowest up, until one gets the box further than {@code moved}.
     *
     * @param grounded the box where it landed, or where it stands
     */
    private Vec3 stepUp(AABB box, AABB grounded, Vec3 displacement, Vec3 moved, float stepHeight) {
        // Vanilla compares step heights as floats.
        this.stepHeights.clear();
        for (int collider = 0; collider < this.colliderCount; collider++) {
            for (double border : this.colliders[collider].heights()) {
                float height = (float) (border + this.origins[3 * collider + Y] - grounded.minY);
                if (height > stepHeight) {
                    break;
                }
                if (height >= 0.0F && height != (float) moved.y && !this.stepHeights.contains(height)) {
                    this.stepHeights.add(height);
                }
            }
        }
        FloatArrays.unstableSort(this.stepHeights.elements(), 0, this.stepHeights.size());

        for (int i = 0; i < this.stepHeights.size(); i++) {
            Vec3 stepped = this.clip(grounded, new Vec3(displacement.x, this.stepHeights.getFloat(i), displacement.z));
            if (stepped.horizontalDistanceSqr() > moved.horizontalDistanceSqr()) {
                return stepped.add(0.0, grounded.minY - box.minY, 0.0);
            }
        }
        return moved;
    }
}
