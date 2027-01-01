package com.synsenetwork.vanadium.terrain;

import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CollisionShapeTest {
    private static final VoxelShape STAIRS = Shapes.or(
            Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0), Shapes.box(0.5, 0.5, 0.0, 1.0, 1.0, 1.0));

    @Test
    void emptyAndFullShapesAreShared() {
        assertSame(CollisionShape.EMPTY, CollisionShape.of(Shapes.empty()));
        assertSame(CollisionShape.FULL_BLOCK, CollisionShape.of(Shapes.block()));
    }

    @Test
    void aCopyIsSolidWhereTheShapeIs() {
        CollisionShape stairs = CollisionShape.of(STAIRS);

        assertArrayEquals(new double[] {0.0, 0.5, 1.0}, stairs.heights());
        assertTrue(stairs.intersects(0.1, 0.1, 0.1, 0.2, 0.2, 0.2));
        assertTrue(stairs.intersects(0.6, 0.6, 0.1, 0.7, 0.7, 0.2));
        assertFalse(stairs.intersects(0.1, 0.6, 0.1, 0.4, 0.7, 0.2));
    }

    @Test
    void touchingIsNotIntersecting() {
        assertFalse(CollisionShape.FULL_BLOCK.intersects(1.0, 0.0, 0.0, 2.0, 1.0, 1.0));
        assertFalse(CollisionShape.of(STAIRS).intersects(0.0, 1.0, 0.0, 1.0, 2.0, 1.0));
    }

    @Test
    void onlyShapesThatLeaveTheirBlockAreLarge() {
        assertFalse(CollisionShape.FULL_BLOCK.isLarge());
        assertFalse(CollisionShape.of(STAIRS).isLarge());
        assertTrue(CollisionShape.of(Shapes.box(0.375, 0.0, 0.375, 0.625, 1.5, 0.625)).isLarge());
        assertTrue(CollisionShape.of(Shapes.box(-0.25, 0.0, 0.0, 0.75, 1.0, 1.0)).isLarge());
    }

    @Test
    void equalShapesAreEqual() {
        CollisionShape slab = CollisionShape.of(Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0));
        CollisionShape sameSlab = CollisionShape.of(Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0));

        assertEquals(slab, sameSlab);
        assertEquals(slab.hashCode(), sameSlab.hashCode());
        assertNotEquals(slab, CollisionShape.of(STAIRS));
    }
}
