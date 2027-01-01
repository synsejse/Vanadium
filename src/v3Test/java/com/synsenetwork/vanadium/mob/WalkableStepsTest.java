package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import net.minecraft.world.phys.shapes.Shapes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Steps from block -17 to -16, which are in different sections, along z = -1. */
final class WalkableStepsTest {
    private static final int FROM_X = -17;
    private static final int TO_X = -16;
    private static final int Z = -1;
    private static final double ROUNDING = 1.0E-6;

    private static final TerrainBlock SLAB = new TerrainBlock(1,
            CollisionShape.of(Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0)), ShapeDependence.NONE);
    private static final TerrainBlock FENCE = new TerrainBlock(1,
            CollisionShape.of(Shapes.box(0.375, 0.0, 0.0, 0.625, 1.5, 1.0)), ShapeDependence.NONE);

    private final FlatTerrain terrain = new FlatTerrain();
    private final WalkableSteps steps = new WalkableSteps(FlatTerrain.GROUND);

    @BeforeEach
    void begin() {
        this.steps.begin(this.terrain);
    }

    @AfterEach
    void end() {
        this.steps.end();
    }

    @Test
    void levelGroundIsWalkedOnInAllDirections() {
        for (int stepX = -1; stepX <= 1; stepX++) {
            for (int stepZ = -1; stepZ <= 1; stepZ++) {
                if (stepX != 0 || stepZ != 0) {
                    assertEquals(0.0, this.steps.step(FlatTerrain.TRAITS, FROM_X, 0.0, Z, stepX, stepZ), ROUNDING);
                }
            }
        }
    }

    @Test
    void aBlockIsClimbedAndTwoAreNot() {
        this.terrain.put(TO_X, 0, Z, FlatTerrain.STONE);
        assertEquals(1.0, this.step(0.0), ROUNDING);

        this.edit(1, FlatTerrain.STONE);
        assertTrue(Double.isNaN(this.step(0.0)));
    }

    @Test
    void aSlabIsClimbedAndAFenceIsNot() {
        this.terrain.put(TO_X, 0, Z, SLAB);
        assertEquals(0.5, this.step(0.0), ROUNDING);

        this.edit(0, FENCE);
        assertTrue(Double.isNaN(this.step(0.0)));
    }

    @Test
    void aBlockUnderALowCeilingIsNotClimbed() {
        this.terrain.put(TO_X, 0, Z, FlatTerrain.STONE);
        this.terrain.put(FROM_X, 1, Z, FlatTerrain.STONE);
        assertTrue(Double.isNaN(this.step(0.0)));
    }

    @Test
    void aBodyStepsDownOneBlockOnly() {
        assertEquals(0.0, this.step(1.0), ROUNDING);
        assertTrue(Double.isNaN(this.step(2.0)));
    }

    /** The body can come a little beside its way, so what does something to it has to be further away. */
    @Test
    void nothingIsWalkableBesideWaterAtTheBodysHeight() {
        this.terrain.put(TO_X, 0, Z + 1, FlatTerrain.WATER);
        assertTrue(Double.isNaN(this.step(0.0)));
    }

    /** It stands above the surface. */
    @Test
    void groundBesideWaterIsWalkable() {
        this.terrain.put(TO_X, -1, Z + 1, FlatTerrain.WATER);
        assertEquals(0.0, this.step(0.0), ROUNDING);

        this.edit(-1, FlatTerrain.WATER);
        assertTrue(Double.isNaN(this.step(0.0)));
    }

    @Test
    void onlyAWideBodyIsStoppedByAGapOfOneBlock() {
        this.terrain.put(TO_X, 0, Z - 1, FENCE);
        this.terrain.put(TO_X, 0, Z + 1, FENCE);
        MobTraits wide = new MobTraits(1.4F, 0.9F, 0.765F, 0.25F, 0.08, 0.6F, 0.42F, 1.0F, 1.0F);
        assertEquals(0.0, this.step(0.0), ROUNDING);
        assertTrue(Double.isNaN(this.steps.step(wide, FROM_X, 0.0, Z, 1, 0)));
    }

    @Test
    void aDiagonalNeedsBothBlocksBesideIt() {
        this.terrain.put(TO_X, 0, Z, FlatTerrain.STONE);
        assertTrue(Double.isNaN(this.steps.step(FlatTerrain.TRAITS, FROM_X, 0.0, Z, 1, 1)));
        assertTrue(Double.isNaN(this.steps.step(FlatTerrain.TRAITS, FROM_X, 0.0, Z, 1, -1)));
        assertEquals(0.0, this.steps.step(FlatTerrain.TRAITS, FROM_X, 0.0, Z, -1, 1), ROUNDING);
    }

    @Test
    void missingTerrainIsNoAnswer() {
        this.steps.end();
        this.steps.begin((x, y, z) -> x == -1 ? null : this.terrain.section(x, y, z));
        assertTrue(Double.isNaN(this.step(0.0)));
        assertTrue(this.steps.isMissing());

        this.steps.end();
        this.steps.begin(this.terrain);
        assertFalse(this.steps.isMissing());
        assertEquals(0.0, this.step(0.0), ROUNDING);
    }

    @Test
    void nothingIsReadAfterTheEnd() {
        this.step(0.0);
        this.steps.end();
        assertThrows(IllegalStateException.class, () -> this.step(0.0));
    }

    private double step(double y) {
        return this.steps.step(FlatTerrain.TRAITS, FROM_X, y, Z, TO_X - FROM_X, 0);
    }

    /** Changes the block that the step leads to, and begins again: within one use the terrain stays as it was read. */
    private void edit(int y, TerrainBlock block) {
        this.steps.end();
        this.terrain.put(TO_X, y, Z, block);
        this.steps.begin(this.terrain);
    }
}
