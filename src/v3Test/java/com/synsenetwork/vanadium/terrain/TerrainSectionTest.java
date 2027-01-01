package com.synsenetwork.vanadium.terrain;

import net.minecraft.world.phys.shapes.Shapes;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TerrainSectionTest {
    private static final TerrainBlock STONE = new TerrainBlock(1, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);
    private static final TerrainBlock GRASS = new TerrainBlock(9, CollisionShape.EMPTY, ShapeDependence.NONE);

    @Test
    void airSectionsShareTheirPages() {
        TerrainSection section = TerrainSection.air(-1, -4, 7);
        TerrainSection other = TerrainSection.air(3, 0, 0);

        assertEquals(0, section.stateId(-1, -49, 127));
        assertTrue(section.isCollisionFree());
        assertSame(section.page(-16, -64, 112), section.page(-1, -49, 127));
        assertSame(section.page(-16, -64, 112), other.page(48, 0, 0));
    }

    @Test
    void everyBlockIsReadAtItsAbsoluteCoordinates() {
        TerrainSection section = TerrainSection.fill(-1, -2, 0,
                (x, y, z) -> new TerrainBlock(stateId(x, y, z), CollisionShape.EMPTY, ShapeDependence.NONE));

        for (int x = -16; x < 0; x++) {
            for (int y = -32; y < -16; y++) {
                for (int z = 0; z < 16; z++) {
                    assertEquals(stateId(x, y, z), section.stateId(x, y, z));
                }
            }
        }
    }

    /** Different for each block of a section. */
    private static int stateId(int x, int y, int z) {
        return 1 + (x & 15) + 16 * (y & 15) + 256 * (z & 15);
    }

    @Test
    void blocksOfOtherSectionsAreRefused() {
        TerrainSection section = TerrainSection.air(-1, 0, 0);

        assertThrows(IllegalArgumentException.class, () -> section.stateId(0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> section.stateId(-17, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> section.stateId(-1, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> section.withBlock(-1, 0, 16, STONE));
    }

    @Test
    void anEditCopiesOnlyItsPage() {
        TerrainSection before = TerrainSection.fill(-1, -1, -1, (x, y, z) -> y < -8 ? STONE : TerrainBlock.AIR);
        TerrainSection after = before.withBlock(-1, -1, -16, GRASS);

        assertEquals(0, before.stateId(-1, -1, -16));
        assertEquals(9, after.stateId(-1, -1, -16));
        assertEquals(0, after.stateId(-2, -1, -16));
        assertNotSame(before.page(-1, -1, -16), after.page(-1, -1, -16));
        for (int x = -16; x < 0; x += TerrainPage.SIZE) {
            for (int y = -16; y < 0; y += TerrainPage.SIZE) {
                for (int z = -16; z < 0; z += TerrainPage.SIZE) {
                    if (x != -4 || y != -4 || z != -16) {
                        assertSame(before.page(x, y, z), after.page(x, y, z));
                    }
                }
            }
        }
    }

    @Test
    void anEditThatChangesNothingCopiesNothing() {
        TerrainSection section = TerrainSection.fill(0, 0, 0, (x, y, z) -> STONE);

        assertSame(section, section.withBlock(5, 5, 5,
                new TerrainBlock(1, CollisionShape.FULL_BLOCK, ShapeDependence.NONE)));
        // The same state can change its shape, as a moving piston does.
        assertNotSame(section, section.withBlock(5, 5, 5,
                new TerrainBlock(1, CollisionShape.EMPTY, ShapeDependence.NONE)));
    }

    @Test
    void pagesOfOneBlockAreShared() {
        TerrainSection section = TerrainSection.fill(0, 0, 0, (x, y, z) -> STONE);

        assertTrue(section.page(0, 0, 0).isUniform());
        assertSame(section.page(0, 0, 0), section.page(15, 15, 15));
    }

    @Test
    void onlyBlocksThatCanStopAnEntityCountForCollisions() {
        TerrainSection air = TerrainSection.air(0, 0, 0);
        TerrainBlock powderSnow = new TerrainBlock(7, CollisionShape.EMPTY, ShapeDependence.ANY_ENTITY);

        assertTrue(air.withBlock(1, 2, 3, GRASS).isCollisionFree());
        assertFalse(air.withBlock(1, 2, 3, powderSnow).isCollisionFree());

        TerrainSection stone = air.withBlock(1, 2, 3, STONE);
        assertFalse(stone.isCollisionFree());
        TerrainSection mined = stone.withBlock(1, 2, 3, TerrainBlock.AIR);
        assertTrue(mined.isCollisionFree());
        assertSame(air.page(1, 2, 3), mined.page(1, 2, 3));
    }

    @Test
    void shapesThatReachOutOfTheirBlockAreNotedUntilTheLastIsGone() {
        TerrainBlock fence = new TerrainBlock(3,
                CollisionShape.of(Shapes.box(0.375, 0.0, 0.375, 0.625, 1.5, 0.625)), ShapeDependence.NONE);
        TerrainSection stone = TerrainSection.fill(-1, -1, -1, (x, y, z) -> STONE);
        assertFalse(TerrainSection.air(-1, -1, -1).hasLargeShapes());
        assertFalse(stone.hasLargeShapes());

        TerrainSection fenced = stone.withBlock(-1, -1, -1, fence).withBlock(-16, -16, -16, fence);
        assertTrue(fenced.hasLargeShapes());
        assertTrue(fenced.withBlock(-1, -1, -1, STONE).hasLargeShapes());
        assertFalse(fenced.withBlock(-1, -1, -1, STONE).withBlock(-16, -16, -16, STONE).hasLargeShapes());
        assertTrue(TerrainSection.fill(-1, -1, -1, (x, y, z) -> fence).hasLargeShapes());
    }
}
