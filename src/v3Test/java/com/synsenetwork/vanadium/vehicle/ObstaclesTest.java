package com.synsenetwork.vanadium.vehicle;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ObstaclesTest {
    private static final AABB BOX = new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);
    private static final List<AABB> EAST = List.of(BOX.move(1.5, 0.0, 0.0));
    private static final List<AABB> WEST = List.of(BOX.move(-1.5, 0.0, 0.0));

    @Test
    void theNearestObstacleStopsTheBoxOnEitherSide() {
        List<AABB> both = List.of(BOX.move(1.75, 0.0, 0.0), EAST.getFirst(), WEST.getFirst());
        assertEquals(0.5, Obstacles.clip(Direction.Axis.X, BOX, both, 2.0));
        assertEquals(-0.5, Obstacles.clip(Direction.Axis.X, BOX, both, -2.0));
        assertEquals(0.25, Obstacles.clip(Direction.Axis.X, BOX, both, 0.25));
    }

    @Test
    void whatIsBesideTheWayOrBehindDoesNotStopIt() {
        assertEquals(2.0, Obstacles.clip(Direction.Axis.X, BOX, WEST, 2.0));
        assertEquals(2.0, Obstacles.clip(Direction.Axis.Z, BOX, EAST, 2.0));
        // It touches the way and isn't in it.
        assertEquals(2.0, Obstacles.clip(Direction.Axis.X, BOX, List.of(BOX.move(1.5, 1.0, 0.0)), 2.0));
    }

    /** Otherwise two boats that were pushed into each other could never part. */
    @Test
    void whatTheBoxIsInsideOfDoesNotHoldIt() {
        List<AABB> around = List.of(BOX.move(0.5, 0.0, 0.0));
        assertEquals(2.0, Obstacles.clip(Direction.Axis.X, BOX, around, 2.0));
        assertEquals(-2.0, Obstacles.clip(Direction.Axis.X, BOX, around, -2.0));
        assertFalse(Obstacles.isEntered(BOX, BOX.move(0.1, 0.0, 0.0), around));
    }

    @Test
    void touchingIsNotEntering() {
        assertFalse(Obstacles.isEntered(BOX, BOX.move(0.5, 0.0, 0.0), EAST));
        assertTrue(Obstacles.isEntered(BOX, BOX.move(0.6, 0.0, 0.0), EAST));
        assertTrue(Obstacles.isFree(BOX, EAST));
        assertFalse(Obstacles.isFree(BOX.move(0.5, 0.0, 0.0), EAST));
    }
}
