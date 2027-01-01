package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MotionSolverTest {
    private static final double ROUNDING = 1.0E-9;
    private static final float STEP_HEIGHT = 0.6F;

    private static final VoxelShape SLAB = Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0);
    private static final VoxelShape FENCE_POST = Shapes.box(0.375, 0.0, 0.375, 0.625, 1.5, 0.625);

    private final MotionSolver solver = new MotionSolver();
    private final TestTerrain terrain = new TestTerrain();

    @Test
    void nothingStopsABoxInAir() {
        Vec3 displacement = new Vec3(0.3, -3.0, 0.7);

        assertEquals(displacement, this.move(body(-0.5, 70.0, -0.5), displacement, true));
    }

    @Test
    void aFallEndsOnTheGroundBelowZero() {
        this.terrain.put(-17, -65, -1, Shapes.block());

        assertMoved(0.0, -0.75, 0.0, this.move(body(-16.5, -63.25, -0.5), new Vec3(0.0, -2.0, 0.0), false));
    }

    @Test
    void wallsStopEachDirection() {
        this.terrain.put(-2, 0, 0, Shapes.block());
        this.terrain.put(2, 0, 0, Shapes.block());
        this.terrain.put(0, 0, -2, Shapes.block());
        this.terrain.put(0, 0, 2, Shapes.block());
        this.terrain.put(0, 3, 0, Shapes.block());
        AABB box = new AABB(0.25, 0.25, 0.25, 0.75, 0.75, 0.75);

        assertMoved(-1.25, 0.0, 0.0, this.move(box, new Vec3(-5.0, 0.0, 0.0), false));
        assertMoved(1.25, 0.0, 0.0, this.move(box, new Vec3(5.0, 0.0, 0.0), false));
        assertMoved(0.0, 0.0, -1.25, this.move(box, new Vec3(0.0, 0.0, -5.0), false));
        assertMoved(0.0, 0.0, 1.25, this.move(box, new Vec3(0.0, 0.0, 5.0), false));
        assertMoved(0.0, 2.25, 0.0, this.move(box, new Vec3(0.0, 5.0, 0.0), false));
    }

    @Test
    void aBoxSlidesAlongAWall() {
        this.terrain.put(1, 0, 0, Shapes.block());

        Vec3 moved = this.move(new AABB(0.25, 0.25, 0.25, 0.75, 0.75, 0.75), new Vec3(0.5, 0.0, 0.25), false);
        assertMoved(0.25, 0.0, 0.25, moved);
    }

    /** The fence stands in the block below the sweep. */
    @Test
    void aFenceReachesOutOfItsBlock() {
        this.terrain.put(-1, -1, -1, FENCE_POST);

        assertMoved(0.0, -0.25, 0.0, this.move(body(-0.5, 0.75, -0.5), new Vec3(0.0, -0.375, 0.0), false));
    }

    @Test
    void aWalkingBoxStepsUpASlab() {
        this.floor();
        this.terrain.put(-16, 0, 0, SLAB);

        // Gravity pulls at what stands: it lands at once, and steps up from there.
        assertMoved(0.5, 0.5, 0.0, this.move(body(-16.5, 0.0, 0.5), new Vec3(0.5, -0.08, 0.0), false));
        assertMoved(0.5, 0.5, 0.0, this.move(body(-16.5, 0.0, 0.5), new Vec3(0.5, 0.0, 0.0), true));
    }

    @Test
    void aBoxThatLandsInTheSameMotionStepsUpFromWhereItLands() {
        this.floor();
        this.terrain.put(-16, 0, 0, SLAB);

        assertMoved(0.5, 0.375, 0.0, this.move(body(-16.5, 0.125, 0.5), new Vec3(0.5, -0.5, 0.0), false));
    }

    @Test
    void aBoxInTheAirDoesNotStepUp() {
        this.floor();
        this.terrain.put(-16, 0, 0, SLAB);

        assertMoved(0.2, 0.0, 0.0, this.move(body(-16.5, 0.0, 0.5), new Vec3(0.5, 0.0, 0.0), false));
    }

    @Test
    void aStepCanBeTooHigh() {
        this.floor();
        this.terrain.put(-16, 0, 0, Shapes.block());

        assertMoved(0.2, 0.0, 0.0, this.move(body(-16.5, 0.0, 0.5), new Vec3(0.5, 0.0, 0.0), true));
    }

    @Test
    void aLowCeilingPreventsTheStep() {
        this.floor();
        this.terrain.put(-16, 0, 0, SLAB);
        this.terrain.put(-17, 2, 0, Shapes.block());

        assertMoved(0.2, 0.0, 0.0, this.move(body(-16.5, 0.0, 0.5), new Vec3(0.5, 0.0, 0.0), true));
    }

    @Test
    void missingTerrainIsNamedAndNotPassedThrough() {
        this.terrain.missing.add(SectionPos.of(0, 0, 0));
        this.terrain.missing.add(SectionPos.of(5, 0, 0));
        AABB box = new AABB(-1.5, 4.0, 4.0, -0.9, 5.8, 4.6);

        MotionResult result = this.solver.solve(this.terrain, box, new Vec3(0.0, 0.0, 0.1), STEP_HEIGHT, true);
        assertEquals(new MotionResult.MissingTerrain(List.of(SectionPos.of(0, 0, 0))), result);

        // The same solver goes on once the terrain is there.
        this.terrain.missing.clear();
        assertMoved(0.0, 0.0, 0.1, this.move(box, new Vec3(0.0, 0.0, 0.1), true));
    }

    @Test
    void onlySectionsThatCanMatterAreReadAndEachOnce() {
        this.move(new AABB(8.2, 8.2, 8.2, 8.8, 8.8, 8.8), new Vec3(0.1, 0.0, 0.0), false);
        assertEquals(List.of(SectionPos.of(0, 0, 0)), this.terrain.reads);

        this.terrain.reads.clear();
        this.move(new AABB(0.2, 0.2, 0.2, 0.8, 0.8, 0.8), new Vec3(0.1, 0.0, 0.0), false);
        assertEquals(7, this.terrain.reads.size());
        assertEquals(7, this.terrain.reads.stream().distinct().count());
        assertFalse(this.terrain.reads.contains(SectionPos.of(-1, -1, -1)));
    }

    @Test
    void blocksJustInsideTheRoundingMarginCountTowardsTheSweepLimit() {
        AABB aligned = new AABB(0, 0, 0, 1, 1, 1);
        MotionResult result = this.solver.solve(this.terrain, aligned, new Vec3(3000, 0, 0), STEP_HEIGHT, true);

        assertEquals(3005 * 5 * 5, assertInstanceOf(MotionResult.SweepTooLarge.class, result).blocks());
        assertTrue(this.terrain.reads.isEmpty());
    }

    @Test
    void aHugeSweepIsRefusedBeforeItReadsAnything() {
        MotionResult result = this.solver.solve(
                this.terrain, body(0.0, 0.0, 0.0), new Vec3(1.0E300, 50.0, 50.0), STEP_HEIGHT, false);

        assertInstanceOf(MotionResult.SweepTooLarge.class, result);
        assertTrue(this.terrain.reads.isEmpty());
    }

    @Test
    void inputOutOfRangeIsRefused() {
        AABB box = body(0.0, 0.0, 0.0);

        assertThrows(IllegalArgumentException.class,
                () -> this.solver.solve(this.terrain, box, new Vec3(Double.NaN, 0.0, 0.0), STEP_HEIGHT, false));
        assertThrows(IllegalArgumentException.class,
                () -> this.solver.solve(this.terrain, body(1.0E9, 0.0, 0.0), Vec3.ZERO, STEP_HEIGHT, false));
        assertThrows(IllegalArgumentException.class,
                () -> this.solver.solve(this.terrain, box, Vec3.ZERO, -1.0F, false));
    }

    @Test
    void shapesThatDependOnTheEntityAreReported() {
        this.terrain.put(0, 0, 0, new TerrainBlock(2, CollisionShape.EMPTY, ShapeDependence.FLUID_WALKERS));
        this.terrain.put(3, 0, 0, new TerrainBlock(3, CollisionShape.EMPTY, ShapeDependence.ANY_ENTITY));
        AABB box = new AABB(0.2, 0.2, 0.2, 0.8, 0.8, 0.8);

        assertEquals(ShapeDependence.FLUID_WALKERS, this.dependence(box, new Vec3(0.1, 0.0, 0.0)));
        assertEquals(ShapeDependence.ANY_ENTITY, this.dependence(box, new Vec3(2.5, 0.0, 0.0)));
        // Beside the sweep they don't matter.
        assertEquals(ShapeDependence.NONE, this.dependence(box.move(1.0, 0.0, 0.0), new Vec3(0.1, 0.0, 0.0)));
    }

    /** A section with a fence has the blocks beside the sweep looked at, which must not change what counts. */
    @Test
    void onlyBlocksInTheSweepMakeItDependOnTheEntity() {
        this.terrain.put(-32, -80, -32, FENCE_POST);
        this.terrain.put(-18, -66, -18, new TerrainBlock(3, CollisionShape.EMPTY, ShapeDependence.ANY_ENTITY));
        Vec3 displacement = new Vec3(0.0, -0.25, 0.0);

        // The sweep ends at the block's top, and then goes past it by less than the tolerance.
        AABB touching = new AABB(-17.875, -64.75, -17.875, -17.125, -63.0, -17.125);
        assertEquals(ShapeDependence.NONE, this.dependence(touching, displacement));
        assertEquals(ShapeDependence.ANY_ENTITY, this.dependence(touching.move(0.0, -0.5E-7, 0.0), displacement));
        assertEquals(ShapeDependence.NONE, this.dependence(touching.move(0.0, 0.5, 0.0), displacement));
    }

    /** What a large shape of an entity-dependent block beside the sweep does to it counts, but not the dependence. */
    @Test
    void aLargeShapeBesideTheSweepStopsTheBoxWithoutItsDependence() {
        this.terrain.put(-17, -65, -17,
                new TerrainBlock(3, CollisionShape.of(FENCE_POST), ShapeDependence.ANY_ENTITY));
        AABB box = body(-16.5, -63.25, -16.5);

        assertMoved(0.0, -0.25, 0.0, this.move(box, new Vec3(0.0, -0.375, 0.0), false));
        assertEquals(ShapeDependence.NONE, this.dependence(box, new Vec3(0.0, -0.375, 0.0)));
    }

    /**
     * On ground where eight sections meet, of which only some have shapes that reach out of their blocks. The boxes'
     * faces lie on the shapes' borders, or beside them by less or more than the tolerance.
     */
    @Test
    void stepsAcrossSectionBordersEndWhereVanillasDo() {
        VoxelShape[] shapes = {Shapes.block(), SLAB, Shapes.or(SLAB, Shapes.box(0.5, 0.5, 0.0, 1.0, 1.0, 1.0))};
        VoxelShape[] largeShapes = {
            FENCE_POST, Shapes.box(-0.25, 0.0, 0.0, 0.75, 1.0, 1.0), Shapes.box(0.0, -0.25, -0.25, 1.0, 1.0, 1.0)
        };
        double[] offsets = {0.0, 0.5E-7, -0.5E-7, 3.0E-7, -3.0E-7};
        Random random = new Random(54321);

        for (int round = 0; round < 50; round++) {
            TestTerrain terrain = new TestTerrain();
            Map<BlockPos, VoxelShape> blocks = new HashMap<>();
            int fencedSections = random.nextInt(256);
            for (BlockPos pos : BlockPos.betweenClosed(-21, -69, -21, -11, -59, -11)) {
                int section = (pos.getX() < -16 ? 1 : 0) + (pos.getY() < -64 ? 2 : 0) + (pos.getZ() < -16 ? 4 : 0);
                VoxelShape shape = pos.getY() < -64 ? Shapes.block() : null;
                if (random.nextInt(6) == 0) {
                    boolean large = (fencedSections >> section & 1) != 0 && random.nextBoolean();
                    shape = large ? largeShapes[random.nextInt(largeShapes.length)]
                            : shapes[random.nextInt(shapes.length)];
                }
                if (shape != null) {
                    blocks.put(pos.immutable(), shape);
                    terrain.put(pos.getX(), pos.getY(), pos.getZ(), shape);
                }
            }

            for (int motion = 0; motion < 200; motion++) {
                double minX = -16.0 + random.nextInt(-16, 9) / 8.0 + offsets[random.nextInt(offsets.length)];
                double minY = -64.0 + random.nextInt(0, 5) / 4.0 + offsets[random.nextInt(offsets.length)];
                double minZ = -16.0 + random.nextInt(-16, 9) / 8.0 + offsets[random.nextInt(offsets.length)];
                AABB box = new AABB(minX, minY, minZ, minX + 0.875, minY + 1.375, minZ + 0.875);
                Vec3 displacement = new Vec3(random.nextInt(-16, 17) / 16.0, random.nextInt(-4, 2) / 16.0,
                        random.nextInt(-16, 17) / 16.0);
                boolean onGround = random.nextBoolean();

                MotionResult result = this.solver.solve(terrain, box, displacement, STEP_HEIGHT, onGround);
                Vec3 expected = vanillaStep(blocks, box, displacement, onGround);
                assertEquals(new MotionResult.Moved(expected, ShapeDependence.NONE), result,
                        () -> box + " by " + displacement + ", on ground: " + onGround);
            }
        }
    }

    /** Also with boxes that start inside a shape, which vanilla lets out but not further in. */
    @Test
    void motionsEndWhereVanillasShapesStopThem() {
        VoxelShape[] shapes = {
            Shapes.block(), SLAB, FENCE_POST,
            Shapes.or(SLAB, Shapes.box(0.5, 0.5, 0.0, 1.0, 1.0, 1.0)),
            Shapes.box(0.40625, 0.0, 0.40625, 0.59375, 1.0, 0.59375).move(0.1837, 0.0, -0.0921)
        };
        Random random = new Random(12345);

        for (int round = 0; round < 50; round++) {
            TestTerrain terrain = new TestTerrain();
            Map<BlockPos, VoxelShape> blocks = new HashMap<>();
            for (BlockPos pos : BlockPos.betweenClosed(-6, -6, -6, 6, 6, 6)) {
                if (random.nextInt(4) == 0) {
                    VoxelShape shape = shapes[random.nextInt(shapes.length)];
                    blocks.put(pos.immutable(), shape);
                    terrain.put(pos.getX(), pos.getY(), pos.getZ(), shape);
                }
            }

            for (int motion = 0; motion < 100; motion++) {
                double minX = random.nextDouble(-2.0, 1.0);
                double minY = random.nextDouble(-2.0, 1.0);
                double minZ = random.nextDouble(-2.0, 1.0);
                AABB box = new AABB(minX, minY, minZ, minX + random.nextDouble(0.1, 1.5),
                        minY + random.nextDouble(0.1, 2.0), minZ + random.nextDouble(0.1, 1.5));
                Vec3 displacement = new Vec3(
                        random.nextDouble(-3.0, 3.0), random.nextDouble(-3.0, 3.0), random.nextDouble(-3.0, 3.0));

                MotionResult result = this.solver.solve(terrain, box, displacement, 0.0F, false);
                assertEquals(new MotionResult.Moved(vanillaMotion(blocks, box, displacement), ShapeDependence.NONE),
                        result, () -> box + " by " + displacement);
            }
        }
    }

    /** What {@code Entity.collideBoundingBox} does, which needs a level. */
    private static Vec3 vanillaMotion(Map<BlockPos, VoxelShape> blocks, AABB box, Vec3 displacement) {
        return vanillaMotion(vanillaColliders(blocks, box.expandTowards(displacement)), box, displacement);
    }

    /** What {@code Entity.collide} does for an entity that steps up {@link #STEP_HEIGHT}. */
    private static Vec3 vanillaStep(Map<BlockPos, VoxelShape> blocks, AABB box, Vec3 displacement, boolean onGround) {
        Vec3 moved = vanillaMotion(blocks, box, displacement);
        boolean landed = displacement.y < 0.0 && moved.y != displacement.y;
        if (!landed && !onGround || moved.x == displacement.x && moved.z == displacement.z) {
            return moved;
        }

        AABB grounded = landed ? box.move(0.0, moved.y, 0.0) : box;
        AABB sweep = grounded.expandTowards(displacement.x, STEP_HEIGHT, displacement.z);
        if (!landed) {
            sweep = sweep.expandTowards(0.0, -1.0E-5F, 0.0);
        }
        List<VoxelShape> colliders = vanillaColliders(blocks, sweep);
        TreeSet<Float> heights = new TreeSet<>();
        for (VoxelShape collider : colliders) {
            for (double border : collider.getCoords(Direction.Axis.Y)) {
                float height = (float) (border - grounded.minY);
                if (height >= 0.0F && height <= STEP_HEIGHT && height != (float) moved.y) {
                    heights.add(height);
                }
            }
        }

        for (float height : heights) {
            Vec3 stepped = vanillaMotion(colliders, grounded, new Vec3(displacement.x, height, displacement.z));
            if (stepped.horizontalDistanceSqr() > moved.horizontalDistanceSqr()) {
                return stepped.subtract(0.0, box.minY - grounded.minY, 0.0);
            }
        }
        return moved;
    }

    /** What {@code BlockCollisions} finds, but from all blocks within two of the sweep, wherever they lie. */
    private static List<VoxelShape> vanillaColliders(Map<BlockPos, VoxelShape> blocks, AABB sweep) {
        VoxelShape sweepShape = Shapes.create(sweep);
        List<VoxelShape> colliders = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(
                Mth.floor(sweep.minX) - 2, Mth.floor(sweep.minY) - 2, Mth.floor(sweep.minZ) - 2,
                Mth.floor(sweep.maxX) + 2, Mth.floor(sweep.maxY) + 2, Mth.floor(sweep.maxZ) + 2)) {
            VoxelShape shape = blocks.get(pos);
            if (shape == null) {
                continue;
            }

            boolean overlaps = shape == Shapes.block()
                    ? sweep.intersects(pos.getX(), pos.getY(), pos.getZ(),
                            pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0)
                    : Shapes.joinIsNotEmpty(shape.move(pos), sweepShape, BooleanOp.AND);
            if (overlaps) {
                colliders.add(shape.move(pos));
            }
        }
        return colliders;
    }

    private static Vec3 vanillaMotion(List<VoxelShape> colliders, AABB box, Vec3 displacement) {
        if (colliders.isEmpty()) {
            return displacement;
        }

        Vec3 moved = Vec3.ZERO;
        for (Direction.Axis axis : Direction.axisStepOrder(displacement)) {
            double distance = Shapes.collide(axis, box.move(moved), colliders, displacement.get(axis));
            moved = moved.with(axis, distance);
        }
        return moved;
    }

    /** A player's box standing at a position. */
    private static AABB body(double x, double y, double z) {
        return new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3);
    }

    private void floor() {
        for (int x = -20; x < -10; x++) {
            for (int z = -2; z <= 2; z++) {
                this.terrain.put(x, -1, z, Shapes.block());
            }
        }
    }

    private Vec3 move(AABB box, Vec3 displacement, boolean onGround) {
        MotionResult result = this.solver.solve(this.terrain, box, displacement, STEP_HEIGHT, onGround);
        return assertInstanceOf(MotionResult.Moved.class, result).displacement();
    }

    private ShapeDependence dependence(AABB box, Vec3 displacement) {
        MotionResult result = this.solver.solve(this.terrain, box, displacement, STEP_HEIGHT, false);
        return assertInstanceOf(MotionResult.Moved.class, result).dependence();
    }

    private static void assertMoved(double x, double y, double z, Vec3 moved) {
        assertEquals(x, moved.x, ROUNDING);
        assertEquals(y, moved.y, ROUNDING);
        assertEquals(z, moved.z, ROUNDING);
    }

    /** Air with the blocks a test puts there. Notes what is read. */
    private static final class TestTerrain implements TerrainView {
        private final Map<SectionPos, TerrainSection> sections = new HashMap<>();
        private final List<SectionPos> missing = new ArrayList<>();
        private final List<SectionPos> reads = new ArrayList<>();

        private void put(int blockX, int blockY, int blockZ, VoxelShape shape) {
            this.put(blockX, blockY, blockZ,
                    new TerrainBlock(1, CollisionShape.of(shape), ShapeDependence.NONE));
        }

        private void put(int blockX, int blockY, int blockZ, TerrainBlock block) {
            SectionPos pos = SectionPos.of(new BlockPos(blockX, blockY, blockZ));
            TerrainSection section = this.sections.getOrDefault(pos, TerrainSection.air(pos.x(), pos.y(), pos.z()));
            this.sections.put(pos, section.withBlock(blockX, blockY, blockZ, block));
        }

        @Override
        public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
            SectionPos pos = SectionPos.of(sectionX, sectionY, sectionZ);
            this.reads.add(pos);
            if (this.missing.contains(pos)) {
                return null;
            }
            return this.sections.getOrDefault(pos, TerrainSection.air(sectionX, sectionY, sectionZ));
        }
    }
}
