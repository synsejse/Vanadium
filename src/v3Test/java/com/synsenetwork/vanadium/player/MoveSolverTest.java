package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MoveSolverTest {
    private static final EntityDimensions PLAYER = EntityDimensions.scalable(0.6F, 1.8F);
    private static final Vec3 START = new Vec3(4.5, 0.0, 4.5);
    private static final Vec3 STEP = new Vec3(4.75, 0.0, 4.5);
    private static final float STEP_HEIGHT = 0.6F;

    /** From the middle of the player to each side, as {@link EntityDimensions} computes it. */
    private static final double HALF_WIDTH = 0.6F / 2.0F;

    /** What vanilla takes off each side of the box at the end before it looks for blocks there. */
    private static final double VANILLA_MARGIN = 1.0E-5F;

    private static final VoxelShape SLAB = Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0);
    private static final VoxelShape FENCE = Shapes.box(0.375, 0.0, 0.375, 0.625, 1.5, 0.625);

    /** Half of it is in the block to the west. */
    private static final VoxelShape SHIFTED = Shapes.box(-0.5, 0.0, 0.0, 0.5, 1.0, 1.0);
    private static final VoxelShape[] SHAPES = {
        Shapes.block(), SLAB, FENCE, SHIFTED,
        Shapes.or(SLAB, Shapes.box(0.5, 0.5, 0.0, 1.0, 1.0, 1.0)),
        Shapes.box(0.0, 0.0, 0.0, 1.0, 0.0625, 1.0),
        Shapes.box(0.45, 0.2, 0.0, 0.5, 0.9, 1.0)
    };

    private final WalkTerrain terrain = new WalkTerrain();
    private final MoveSolver solver = new MoveSolver(WalkTerrain.blocks());

    private MoveResult solve(Vec3 from, Vec3 to) {
        return this.solver.solve(new MoveBase(1, 0, from, PLAYER, STEP_HEIGHT, this.terrain), from, to);
    }

    private SolvedMove solved(Vec3 from, Vec3 to) {
        return assertInstanceOf(SolvedMove.class, this.solve(from, to));
    }

    private void assertLeftToVanilla(Vec3 from, Vec3 to) {
        assertEquals(MoveResult.Unsolved.LEFT_TO_VANILLA, this.solve(from, to));
    }

    @Test
    void aStepOnTheFloorGetsAllTheWay() {
        SolvedMove move = this.solved(START, STEP);

        assertEquals(new Vec3(0.25, 0.0, 0.0), move.displacement());
        assertEquals(STEP, move.to());
        assertTrue(move.answers(1, PLAYER.makeBoundingBox(START), new Vec3(0.25, 0.0, 0.0), STEP_HEIGHT));
        assertNotNull(move.target());
    }

    @Test
    void anAnswerIsForOneLifeOneBoxOneMovementAndOneStepHeight() {
        SolvedMove move = this.solved(START, STEP);

        assertFalse(move.answers(2, move.from(), move.movement(), STEP_HEIGHT));
        assertFalse(move.answers(1, PLAYER.makeBoundingBox(STEP), move.movement(), STEP_HEIGHT));
        assertFalse(move.answers(1, move.from(), new Vec3(Math.nextUp(0.25), 0.0, 0.0), STEP_HEIGHT));
        assertFalse(move.answers(1, move.from(), move.movement(), 1.0F));
    }

    @Test
    void waterAndMovingBlocksAreLeftToVanilla() {
        for (TerrainBlock block : new TerrainBlock[] {WalkTerrain.WATER, WalkTerrain.MOVING}) {
            this.terrain.put(5, 0, 4, block);
            this.assertLeftToVanilla(START, STEP);
        }

        this.terrain.put(5, 0, 4, TerrainBlock.AIR);
        this.solved(START, STEP);
    }

    /** Vanilla has to send the player back, and learns how far the move got them. */
    @Test
    void aWallStopsThePlayerAndKeepsTheEnd() {
        this.terrain.put(5, 0, 4, WalkTerrain.STONE);
        this.terrain.put(5, 1, 4, WalkTerrain.STONE);
        SolvedMove move = this.solved(START, START.add(0.5, 0.0, 0.25));

        assertEquals(5.0 - PLAYER.makeBoundingBox(START).maxX, move.displacement().x);
        assertEquals(0.25, move.displacement().z);
        assertNull(move.target());
    }

    /** As a client walks that has already stopped at the wall itself. */
    @Test
    void alongAWallThePlayerGetsAllTheWay() {
        this.terrain.put(5, 0, 4, WalkTerrain.STONE);
        this.terrain.put(5, 1, 4, WalkTerrain.STONE);
        Vec3 atWall = new Vec3(4.5 + (5.0 - PLAYER.makeBoundingBox(START).maxX), 0.0, 4.25);
        SolvedMove move = this.solved(atWall, atWall.add(0.0, 0.0, 0.25));

        assertEquals(new Vec3(0.0, 0.0, 0.25), move.displacement());
        assertNotNull(move.target());
    }

    @Test
    void aSlabCarriesThePlayerWhoStepsOnIt() {
        this.terrain.put(5, 0, 4, WalkTerrain.SLAB);
        Vec3 onSlab = STEP.add(0.0, 0.5, 0.0);
        SolvedMove up = this.solved(START, onSlab);
        assertEquals(new Vec3(0.25, 0.5, 0.0), up.displacement());
        assertNotNull(up.target());

        // And not the one who walks into it: how far that goes depends on whether they stand on the floor.
        this.assertLeftToVanilla(START, STEP);
        assertNull(this.solved(onSlab, onSlab.add(0.25, -0.25, 0.0)).target());
    }

    /** Its shape reaches out of its block, but not to the player. */
    @Test
    void besideAFenceTheEndIsFree() {
        this.terrain.put(5, 0, 4, WalkTerrain.FENCE);
        SolvedMove move = this.solved(START, STEP);

        assertEquals(new Vec3(0.25, 0.0, 0.0), move.displacement());
        assertNotNull(move.target());
    }

    @Test
    void aFenceStopsThePlayerAndKeepsTheEnd() {
        this.terrain.put(5, 0, 4, WalkTerrain.FENCE);
        SolvedMove move = this.solved(START, START.add(0.7, 0.0, 0.0));

        assertEquals(5.375 - PLAYER.makeBoundingBox(START).maxX, move.displacement().x);
        assertNull(move.target());
    }

    /** Only the jump gets the head into it. */
    @Test
    void aFenceAboveTheHeadOnlyCountsForWhoReachesIt() {
        this.terrain.put(4, 2, 4, WalkTerrain.FENCE);

        assertNotNull(this.solved(START, START.add(0.1, 0.0, 0.0)).target());
        assertNull(this.solved(START, START.add(0.0, 0.3, 0.0)).target());
    }

    /** Neither the player's feet nor their head get into the block that the shape belongs to. */
    @Test
    void aShapeThatReachesInFromTheNextBlockIsFound() {
        this.terrain.put(6, 0, 4, block(SHIFTED));

        assertNotNull(this.solved(START, STEP).target());
        assertNull(this.solved(START, new Vec3(5.3, 0.0, 4.5)).target());
    }

    /** The box goes around all of the shape, so that none of its sides crosses one of the box's. */
    @Test
    void aThinShapeInsideTheBoxIsFound() {
        TerrainBlock rod = block(Shapes.box(0.49, 0.9, 0.49, 0.51, 0.92, 0.51));
        this.terrain.put(4, 0, 4, rod);
        assertNull(this.solved(START, START.add(0.05, 0.0, 0.0)).target());

        // And past it.
        assertNotNull(this.solved(START.add(0.0, 0.0, 1.0), START.add(0.05, 0.0, 1.0)).target());
    }

    @Test
    void whoStartsInsideABlockIsOnlyFreeOutsideOfIt() {
        this.terrain.put(3, 0, 4, WalkTerrain.STONE);
        Vec3 inStone = new Vec3(4.2, 0.0, 4.5);
        assertNull(this.solved(inStone, inStone.add(0.05, 0.0, 0.0)).target());
        SolvedMove outOfStone = this.solved(inStone, inStone.add(0.2, 0.0, 0.0));
        assertEquals(outOfStone.movement(), outOfStone.displacement());
        assertNotNull(outOfStone.target());

        this.terrain.put(3, 0, 4, TerrainBlock.AIR);
        this.terrain.put(4, 0, 4, WalkTerrain.FENCE);
        assertNull(this.solved(START, STEP).target());
        SolvedMove outOfFence = this.solved(START, START.add(0.8, 0.0, 0.0));
        assertEquals(outOfFence.movement(), outOfFence.displacement());
        assertNotNull(outOfFence.target());
    }

    /** Vanilla ignores the outermost 1.0E-5 of the box, so what gets further in than that has to be found. */
    @Test
    void theEndIsFreeUpToVanillasMargin() {
        for (TerrainBlock wall : new TerrainBlock[] {
                WalkTerrain.STONE, block(Shapes.box(0.0, 0.0, 0.0, 0.3, 1.0, 1.0))}) {
            this.terrain.put(5, 0, 4, wall);
            this.terrain.put(5, 1, 4, wall);
            for (double depth : new double[] {-1.0E-6, 0.0, 5.0E-6, 9.5E-6}) {
                assertNotNull(this.solved(START, new Vec3(5.0 + depth - HALF_WIDTH, 0.0, 4.5)).target(),
                        () -> wall + " at " + depth);
            }
            for (double depth : new double[] {1.02E-5, 2.0E-5, 1.0E-3}) {
                assertNull(this.solved(START, new Vec3(5.0 + depth - HALF_WIDTH, 0.0, 4.5)).target(),
                        () -> wall + " at " + depth);
            }
        }
    }

    /**
     * Vanilla looks one block further where the box is within its tolerance of a border, and a piston may be moving
     * something from there to the player. On both sides, also at negative coordinates.
     */
    @Test
    void aMovingBlockIsLeftToVanillaFromAsFarAsItLooks() {
        double besideBorder = 5.0 - 5.0E-8 - HALF_WIDTH;
        this.terrain.put(6, 0, 4, WalkTerrain.MOVING);
        this.assertLeftToVanilla(START, new Vec3(besideBorder, 0.0, 4.5));
        this.solved(START, new Vec3(besideBorder - 1.0E-6, 0.0, 4.5));

        this.terrain.put(-7, 0, 4, WalkTerrain.MOVING);
        Vec3 west = new Vec3(-4.5, 0.0, 4.5);
        this.assertLeftToVanilla(west, new Vec3(-besideBorder, 0.0, 4.5));
        this.solved(west, new Vec3(-besideBorder + 1.0E-6, 0.0, 4.5));
    }

    /** As on a bridge. Vanilla doesn't look there for the surface of a fluid, which never leaves its block. */
    @Test
    void waterUnderTheFloorAndBesideTheWayDoesNotMatter() {
        this.terrain.put(4, -2, 4, WalkTerrain.WATER);
        this.terrain.put(6, 0, 4, WalkTerrain.WATER);

        assertNotNull(this.solved(START, STEP).target());
    }

    @Test
    void aShapeThatDependsOnThePlayerIsLeftToVanillaFromTheNextBlock() {
        this.terrain.put(6, 0, 4, new TerrainBlock(7, CollisionShape.EMPTY, ShapeDependence.ANY_ENTITY));

        this.assertLeftToVanilla(START, STEP);
    }

    /** Gravity makes the player land, and who lands steps up whether or not they stood before. */
    @Test
    void whoLandsStepsUp() {
        this.terrain.put(5, 0, 4, WalkTerrain.SLAB);
        SolvedMove move = this.solved(START, STEP.add(0.0, -0.08, 0.0));

        assertEquals(new Vec3(0.25, 0.5, 0.0), move.displacement());
        assertNull(move.target());
    }

    /** Without the step the move has an answer. But a standing player would step up, into what nobody knows. */
    @Test
    void whatOnlyAStepReachesCounts() {
        Vec3 from = new Vec3(4.5, 13.0, 4.5);
        Vec3 to = from.add(0.5, 0.0, 0.0);
        this.solved(from, to);
        this.terrain.put(5, 13, 4, WalkTerrain.STONE);
        this.terrain.put(5, 14, 4, WalkTerrain.STONE);
        assertEquals(MoveResult.Unsolved.MISSING_TERRAIN, this.solve(from, to));

        this.terrain.put(4, 3, 4, WalkTerrain.MOVING);
        this.solved(START, START.add(0.5, 0.0, 0.0));
        this.terrain.put(5, 0, 4, WalkTerrain.STONE);
        this.assertLeftToVanilla(START, START.add(0.5, 0.0, 0.0));
    }

    @Test
    void anAnswerNotesEachSectionAroundTheWayOnce() {
        SolvedMove move = this.solved(new Vec3(15.2, 0.0, 15.2), new Vec3(15.3, 0.0, 15.2));

        assertNotNull(move.target());
        assertEquals(8, move.sections().size());
        assertEquals(8, move.sections().stream().distinct().count());
    }

    /**
     * Among random blocks, with half of the ends within a few margins of a border between blocks, and as far out as
     * coordinates round the most. Near the margin the solver may leave a free end to vanilla, but not the reverse.
     */
    @Test
    void noEndIsFreeWhereVanillaFindsABlock() {
        Random random = new Random(12345);
        int free = 0;
        int occupied = 0;
        for (int origin : new int[] {0, -1, 16, -16, 29_999_980, -29_999_980}) {
            for (int round = 0; round < 50; round++) {
                Map<BlockPos, VoxelShape> blocks = randomBlocks(random, origin, 10);
                TerrainView view = terrainOf(blocks);
                for (int i = 0; i < 20; i++) {
                    Vec3 from = new Vec3(origin + random.nextDouble(-1.0, 1.0), random.nextDouble(-1.5, 0.5),
                            origin + random.nextDouble(-1.0, 1.0));
                    double toX = i % 2 == 0
                            ? origin + random.nextInt(-1, 2) + random.nextDouble(-3.0E-5, 3.0E-5) - HALF_WIDTH
                            : from.x + random.nextDouble(-0.7, 0.7);
                    Vec3 to = new Vec3(toX, from.y + random.nextDouble(-0.5, 0.5),
                            from.z + random.nextDouble(-0.7, 0.7));
                    SolvedMove move = assertInstanceOf(SolvedMove.class,
                            this.solver.solve(new MoveBase(1, 0, from, PLAYER, 0.0F, view), from, to));

                    if (move.target() != null) {
                        free++;
                        AABB end = PLAYER.makeBoundingBox(from).move(to.x - from.x, to.y - from.y, to.z - from.z)
                                .deflate(VANILLA_MARGIN);
                        assertTrue(shapesIn(blocks, end).isEmpty(), () -> from + " to " + to + " in " + blocks);
                    } else {
                        occupied++;
                        AABB end = PLAYER.makeBoundingBox(to);
                        assertFalse(shapesIn(blocks, end).isEmpty(), () -> from + " to " + to + " in " + blocks);
                    }
                }
            }
        }
        assertTrue(free > 0 && occupied > 0);
    }

    /** And it has no answer exactly where vanilla's depends on whether the player stands on something. */
    @Test
    void anAnswerIsVanillasWhetherOrNotThePlayerStands() {
        Random random = new Random(54321);
        int steppedUp = 0;
        int undecided = 0;
        for (int round = 0; round < 300; round++) {
            Map<BlockPos, VoxelShape> blocks = randomBlocks(random, 0, 4);
            TerrainView view = terrainOf(blocks);
            for (int i = 0; i < 20; i++) {
                // At the height of a block or a slab, where the player can stand on one.
                Vec3 from = new Vec3(random.nextDouble(-1.0, 1.0), 0.5 * random.nextInt(-2, 2),
                        random.nextDouble(-1.0, 1.0));
                Vec3 to = from.add(random.nextDouble(-0.7, 0.7), i % 2 == 0 ? 0.0 : random.nextDouble(-0.5, 0.5),
                        random.nextDouble(-0.7, 0.7));
                AABB start = PLAYER.makeBoundingBox(from);
                Vec3 movement = to.subtract(from);
                Vec3 standing = vanillaCollide(blocks, start, movement, true);
                Vec3 falling = vanillaCollide(blocks, start, movement, false);

                MoveResult result = this.solver.solve(new MoveBase(1, 0, from, PLAYER, STEP_HEIGHT, view), from, to);
                if (result instanceof SolvedMove move) {
                    assertEquals(standing, move.displacement(), () -> from + " to " + to + " in " + blocks);
                    assertEquals(falling, move.displacement(), () -> from + " to " + to + " in " + blocks);
                    if (movement.y <= 0.0 && move.displacement().y > 0.1) {
                        steppedUp++;
                    }
                } else {
                    assertEquals(MoveResult.Unsolved.LEFT_TO_VANILLA, result);
                    assertNotEquals(standing, falling, () -> from + " to " + to + " in " + blocks);
                    undecided++;
                }
            }
        }
        assertTrue(steppedUp > 0 && undecided > 0);
    }

    @Test
    void sinkingIntoTheFloorEndsOnIt() {
        SolvedMove move = this.solved(START, START.add(0.0, -0.3, 0.0));

        assertEquals(0.0, move.displacement().y);
        assertNull(move.target());
    }

    /** Who stands a little in a wall may not walk on into it. */
    @Test
    void aBoxThatTouchesAWallDoesNotGetIntoIt() {
        this.terrain.put(5, 0, 4, WalkTerrain.STONE);
        Vec3 inWall = new Vec3(4.700005, 0.0, 4.5);

        assertNull(this.solved(inWall, inWall.add(0.2, 0.0, 0.0)).target());
    }

    @Test
    void aLongMoveIsLeftToVanilla() {
        this.assertLeftToVanilla(START, START.add(10.5, 0.0, 0.0));
    }

    /** On both sides of a border at negative coordinates. */
    @Test
    void aChangeInAnySectionOnTheWayEndsTheAnswer() {
        SolvedMove move = this.solved(new Vec3(-15.9, 0.0, -8.5), new Vec3(-16.1, 0.0, -8.5));
        assertTrue(move.isCurrent(this.terrain));

        this.terrain.put(-30, 9, -3, WalkTerrain.STONE);
        assertFalse(move.isCurrent(this.terrain));

        SolvedMove again = this.solved(move.to(), new Vec3(-15.9, 0.0, -8.5));
        this.terrain.put(20, 9, 20, WalkTerrain.STONE);
        assertTrue(again.isCurrent(this.terrain));
        this.terrain.remove(-1, 0, -1);
        assertFalse(again.isCurrent(this.terrain));
    }

    private static Optional<BlockPos> support(SolvedMove move) {
        Footing footing = move.footing();
        assertNotNull(footing);
        return footing.support();
    }

    /** Across the border between two blocks the nearer one holds the player, also where a slab lies on the floor. */
    @Test
    void theNearestBlockBelowTheFeetHoldsThePlayer() {
        assertEquals(Optional.of(new BlockPos(4, -1, 4)), support(this.solved(START, STEP)));
        assertEquals(Optional.of(new BlockPos(5, -1, 4)), support(this.solved(START, new Vec3(5.1, 0.0, 4.5))));

        this.terrain.put(5, 0, 4, WalkTerrain.SLAB);
        assertEquals(Optional.of(new BlockPos(5, 0, 4)), support(this.solved(START, new Vec3(4.75, 0.5, 4.5))));
    }

    @Test
    void anAnswerEndsWithTheBlockThatHoldsThePlayer() {
        SolvedMove move = this.solved(START, STEP);
        assertTrue(move.isCurrent(this.terrain));

        this.terrain.put(4, -1, 4, TerrainBlock.AIR);
        assertFalse(move.isCurrent(this.terrain));
    }

    /** Vanilla takes the higher coordinates where two blocks are equally near. */
    @Test
    void betweenTwoBlocksVanillasOrderDecides() {
        assertEquals(Optional.of(new BlockPos(5, -1, 4)), support(this.solved(START, new Vec3(5.0, 0.0, 4.5))));
    }

    @Test
    void nothingHoldsAPlayerInTheAir() {
        assertEquals(Optional.empty(), support(this.solved(START, START.add(0.0, 0.4, 0.0))));
    }

    /** Its shape reaches half a block out of the one that it belongs to. */
    @Test
    void aFenceHoldsWhoStandsOnIt() {
        this.terrain.put(4, 0, 4, WalkTerrain.FENCE);
        Vec3 onFence = new Vec3(4.5, 1.5, 4.5);

        assertEquals(Optional.of(new BlockPos(4, 0, 4)), support(this.solved(onFence, onFence.add(0.1, 0.0, 0.0))));
    }

    /** The floor below a wall that the player touches may or may not reach below the feet, but is further away. */
    @Test
    void theFloorBelowAWallIsNoReasonToDoubt() {
        Vec3 atWall = new Vec3(5.0 - HALF_WIDTH, 0.0, 4.5);
        this.terrain.put(5, 0, 4, WalkTerrain.STONE);
        this.terrain.put(5, 1, 4, WalkTerrain.STONE);

        assertEquals(Optional.of(new BlockPos(4, -1, 4)), support(this.solved(START, atWall)));
    }

    /** With a hole below the player, the edge that they just touch would decide. */
    @Test
    void anEdgeThatMayHoldThePlayerIsLeftToVanilla() {
        for (BlockPos pos : BlockPos.betweenClosed(3, -1, 3, 4, -1, 5)) {
            this.terrain.put(pos.getX(), pos.getY(), pos.getZ(), TerrainBlock.AIR);
        }

        assertNull(this.solved(START, new Vec3(5.0 - HALF_WIDTH, 0.0, 4.5)).footing());
    }

    /** What the player stands on and in counts from the block that they touch, whatever its height. */
    @Test
    void onlyWhoTouchesNoFluidIsDry() {
        assertTrue(this.solved(START, STEP).dry());

        this.terrain.put(5, -1, 4, WalkTerrain.WET_SLAB);
        assertTrue(this.solved(START, STEP).dry());
        this.terrain.put(5, 0, 4, WalkTerrain.WET_SLAB);
        SolvedMove onSlab = this.solved(START, STEP.add(0.0, 0.5, 0.0));
        assertNotNull(onSlab.target());
        assertFalse(onSlab.dry());
    }

    @Test
    void whoEndsInABlockGetsNoAnswerAboutTheEnd() {
        this.terrain.put(5, 0, 4, WalkTerrain.STONE);
        SolvedMove move = this.solved(START, START.add(0.5, 0.0, 0.0));

        assertNull(move.target());
        assertNull(move.footing());
        assertFalse(move.dry());
    }

    /** At heights where players stand, and as far out as coordinates round the most. */
    @Test
    void theSupportIsVanillas() {
        Random random = new Random(98765);
        int held = 0;
        int free = 0;
        int doubtful = 0;
        for (int origin : new int[] {0, -1, 16, -16, 29_999_980, -29_999_980}) {
            for (int round = 0; round < 50; round++) {
                Map<BlockPos, VoxelShape> blocks = randomBlocks(random, origin, 4);
                TerrainView view = terrainOf(blocks);
                for (int i = 0; i < 20; i++) {
                    Vec3 from = new Vec3(origin + random.nextDouble(-1.0, 1.0), 0.5 * random.nextInt(-2, 3),
                            origin + random.nextDouble(-1.0, 1.0));
                    // Some ends are in the middle between two blocks, or have a side on the border of one.
                    double toX = switch (i % 4) {
                        case 0 -> origin + random.nextInt(-1, 2);
                        case 1 -> origin + random.nextInt(-1, 2) - HALF_WIDTH;
                        default -> from.x + random.nextDouble(-0.7, 0.7);
                    };
                    Vec3 to = new Vec3(toX, from.y, from.z + random.nextDouble(-0.7, 0.7));
                    SolvedMove move = assertInstanceOf(SolvedMove.class,
                            this.solver.solve(new MoveBase(1, 0, from, PLAYER, 0.0F, view), from, to));
                    if (move.target() == null) {
                        continue;
                    }

                    Footing footing = move.footing();
                    if (footing == null) {
                        doubtful++;
                        continue;
                    }
                    assertEquals(vanillaSupport(blocks, footing.area(), to), footing.support(),
                            () -> from + " to " + to + " in " + blocks);
                    if (footing.support().isPresent()) {
                        held++;
                    } else {
                        free++;
                    }
                }
            }
        }
        assertTrue(held > 0 && free > 0 && doubtful < held);
    }

    @Test
    void missingTerrainGivesNoAnswer() {
        this.terrain.remove(0, 0, 0);

        assertEquals(MoveResult.Unsolved.MISSING_TERRAIN, this.solve(START, STEP));
    }

    private static TerrainBlock block(VoxelShape shape) {
        return new TerrainBlock(6, CollisionShape.of(shape), ShapeDependence.NONE);
    }

    /**
     * Around x = z = {@code origin} and y = 0, in the order in which vanilla looks at blocks.
     *
     * @param rarity one in how many blocks isn't air
     */
    private static Map<BlockPos, VoxelShape> randomBlocks(Random random, int origin, int rarity) {
        Map<BlockPos, VoxelShape> blocks = new LinkedHashMap<>();
        for (BlockPos pos : BlockPos.betweenClosed(origin - 4, -4, origin - 4, origin + 4, 4, origin + 4)) {
            if (random.nextInt(rarity) == 0) {
                blocks.put(pos.immutable(), SHAPES[random.nextInt(SHAPES.length)]);
            }
        }
        return blocks;
    }

    private static TerrainView terrainOf(Map<BlockPos, VoxelShape> blocks) {
        Map<SectionPos, TerrainSection> sections = new HashMap<>();
        blocks.forEach((pos, shape) -> sections.compute(SectionPos.of(pos), (at, known) -> {
            TerrainSection section = known == null ? TerrainSection.air(at.x(), at.y(), at.z()) : known;
            return section.withBlock(pos.getX(), pos.getY(), pos.getZ(), block(shape));
        }));
        return (x, y, z) -> sections.computeIfAbsent(SectionPos.of(x, y, z), _ -> TerrainSection.air(x, y, z));
    }

    /** What vanilla's {@code BlockCollisions} finds in a box, which needs a level. */
    private static List<VoxelShape> shapesIn(Map<BlockPos, VoxelShape> blocks, AABB box) {
        VoxelShape boxShape = Shapes.create(box);
        List<VoxelShape> found = new ArrayList<>();
        blocks.forEach((pos, shape) -> {
            boolean inside = shape == Shapes.block()
                    ? box.intersects(pos)
                    : Shapes.joinIsNotEmpty(shape.move(pos), boxShape, BooleanOp.AND);
            if (inside) {
                found.add(shape.move(pos));
            }
        });
        return found;
    }

    /**
     * {@code CollisionGetter.findSupportingBlock}, which needs a level. Like vanilla's {@code BlockCollisions} it asks
     * blocks beside the area only for shapes that reach out of them, and none that are beside it along two axes.
     */
    private static Optional<BlockPos> vanillaSupport(Map<BlockPos, VoxelShape> blocks, AABB area, Vec3 position) {
        BlockPos first = BlockPos.containing(area.minX - 1.0E-7, area.minY - 1.0E-7, area.minZ - 1.0E-7);
        BlockPos last = BlockPos.containing(area.maxX + 1.0E-7, area.maxY + 1.0E-7, area.maxZ + 1.0E-7);
        VoxelShape areaShape = Shapes.create(area);
        BlockPos support = null;
        double supportDistance = Double.MAX_VALUE;
        for (Map.Entry<BlockPos, VoxelShape> entry : blocks.entrySet()) {
            BlockPos pos = entry.getKey();
            VoxelShape shape = entry.getValue();
            int outside = 0;
            boolean reached = true;
            for (Direction.Axis axis : Direction.Axis.values()) {
                int beside = Math.max(first.get(axis) - pos.get(axis), pos.get(axis) - last.get(axis));
                outside += beside > 0 ? 1 : 0;
                reached &= beside <= 1;
            }
            boolean large = shape == FENCE || shape == SHIFTED;
            boolean inside = shape == Shapes.block()
                    ? area.intersects(pos)
                    : Shapes.joinIsNotEmpty(shape.move(pos), areaShape, BooleanOp.AND);
            if (!reached || outside > 1 || outside == 1 && !large || !inside) {
                continue;
            }

            double distance = pos.distToCenterSqr(position);
            if (distance < supportDistance
                    || distance == supportDistance && (support == null || support.compareTo(pos) < 0)) {
                support = pos;
                supportDistance = distance;
            }
        }
        return Optional.ofNullable(support);
    }

    /** What {@code Entity.collide} does among blocks, which needs a level. */
    private static Vec3 vanillaCollide(Map<BlockPos, VoxelShape> blocks, AABB box, Vec3 movement, boolean onGround) {
        Vec3 flat = collideWith(shapesIn(blocks, box.expandTowards(movement)), box, movement);
        boolean landed = movement.y < 0.0 && flat.y != movement.y;
        if (!landed && !onGround || flat.x == movement.x && flat.z == movement.z) {
            return flat;
        }

        AABB grounded = landed ? box.move(0.0, flat.y, 0.0) : box;
        AABB sweep = grounded.expandTowards(movement.x, STEP_HEIGHT, movement.z);
        if (!landed) {
            sweep = sweep.expandTowards(0.0, -1.0E-5F, 0.0);
        }
        List<VoxelShape> colliders = shapesIn(blocks, sweep);
        TreeSet<Float> heights = new TreeSet<>();
        for (VoxelShape collider : colliders) {
            for (double border : collider.getCoords(Direction.Axis.Y)) {
                float height = (float) (border - grounded.minY);
                if (height >= 0.0F && height <= STEP_HEIGHT && height != (float) flat.y) {
                    heights.add(height);
                }
            }
        }
        for (float height : heights) {
            Vec3 stepped = collideWith(colliders, grounded, new Vec3(movement.x, height, movement.z));
            if (stepped.horizontalDistanceSqr() > flat.horizontalDistanceSqr()) {
                return stepped.subtract(0.0, box.minY - grounded.minY, 0.0);
            }
        }
        return flat;
    }

    /** {@code Entity.collideWithShapes}. */
    private static Vec3 collideWith(List<VoxelShape> colliders, AABB box, Vec3 movement) {
        if (colliders.isEmpty()) {
            return movement;
        }

        Vec3 moved = Vec3.ZERO;
        for (Direction.Axis axis : Direction.axisStepOrder(movement)) {
            double distance = movement.get(axis);
            if (distance != 0.0) {
                moved = moved.with(axis, Shapes.collide(axis, box.move(moved), colliders, distance));
            }
        }
        return moved;
    }
}
