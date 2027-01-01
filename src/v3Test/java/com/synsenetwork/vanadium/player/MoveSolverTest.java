package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.TerrainBlock;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MoveSolverTest {
    private static final EntityDimensions PLAYER = EntityDimensions.scalable(0.6F, 1.8F);
    private static final Vec3 START = new Vec3(4.5, 0.0, 4.5);
    private static final Vec3 STEP = new Vec3(4.75, 0.0, 4.5);

    private final WalkTerrain terrain = new WalkTerrain();
    private final MoveSolver solver = new MoveSolver(WalkTerrain.changingShapes());

    private MoveResult solve(Vec3 from, Vec3 to) {
        return this.solver.solve(new MoveBase(1, 0, from, PLAYER, this.terrain), from, to);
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
        assertTrue(move.answers(1, PLAYER.makeBoundingBox(START), new Vec3(0.25, 0.0, 0.0)));
    }

    @Test
    void anAnswerIsForOneLifeOneBoxAndOneMovement() {
        SolvedMove move = this.solved(START, STEP);

        assertFalse(move.answers(2, move.from(), move.movement()));
        assertFalse(move.answers(1, PLAYER.makeBoundingBox(STEP), move.movement()));
        assertFalse(move.answers(1, move.from(), new Vec3(Math.nextUp(0.25), 0.0, 0.0)));
    }

    @Test
    void wallsSlabsFencesWaterAndMovingBlocksAreLeftToVanilla() {
        for (TerrainBlock block : new TerrainBlock[] {WalkTerrain.STONE, WalkTerrain.SLAB, WalkTerrain.FENCE,
                WalkTerrain.WATER, WalkTerrain.MOVING}) {
            this.terrain.put(5, 0, 4, block);
            this.assertLeftToVanilla(START, STEP);
        }

        this.terrain.put(5, 0, 4, TerrainBlock.AIR);
        this.solved(START, STEP);
    }

    /** Vanilla has to send the player back. */
    @Test
    void sinkingIntoTheFloorIsLeftToVanilla() {
        this.assertLeftToVanilla(START, START.add(0.0, -0.3, 0.0));
    }

    /** Who stands a little in a wall may not walk on into it. */
    @Test
    void aBoxThatTouchesAWallDoesNotGetIntoIt() {
        this.terrain.put(5, 0, 4, WalkTerrain.STONE);
        Vec3 inWall = new Vec3(4.700005, 0.0, 4.5);

        this.assertLeftToVanilla(inWall, inWall.add(0.2, 0.0, 0.0));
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

    @Test
    void missingTerrainGivesNoAnswer() {
        this.terrain.remove(0, 0, 0);

        assertEquals(MoveResult.Unsolved.MISSING_TERRAIN, this.solve(START, STEP));
    }
}
