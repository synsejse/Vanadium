package com.synsenetwork.vanadium.vehicle;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BoatSurroundingsTest {
    private static final BlockPos MIDDLE = new BlockPos(0, 1, 0);

    /** Vanilla's first level of falling water, behind a source and seven of flowing water. */
    private static final int FALLING_LEVEL = 8;
    private static final int LEVELS = 16;

    private final BoatSurroundings surroundings = new BoatSurroundings(PondTerrain.BLOCKS);

    @Test
    void currentsAreVanillas() {
        Random random = new Random(7);
        for (int round = 0; round < 5_000; round++) {
            PondTerrain terrain = new PondTerrain().place(MIDDLE, water(random.nextInt(FALLING_LEVEL)));
            for (Direction direction : Direction.Plane.HORIZONTAL) {
                BlockPos beside = MIDDLE.relative(direction);
                terrain.place(beside, anything(random)).place(beside.below(), anything(random));
            }

            this.surroundings.begin(terrain);
            Vec3 expected = terrain.getFluidState(MIDDLE).getFlow(terrain, MIDDLE);
            assertEquals(expected, this.surroundings.flow(MIDDLE.getX(), MIDDLE.getY(), MIDDLE.getZ()));
            assertFalse(this.surroundings.isUnsupported());
        }
    }

    private static BlockState anything(Random random) {
        return switch (random.nextInt(5)) {
            case 0 -> Blocks.AIR.defaultBlockState();
            case 1 -> Blocks.STONE.defaultBlockState();
            case 2 -> Blocks.LAVA.defaultBlockState();
            default -> water(random.nextInt(LEVELS));
        };
    }

    private static BlockState water(int level) {
        return Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, level);
    }

    /** Whether a waterfall pulls a boat down depends on faces that no turn knows. */
    @Test
    void fallingWaterIsLeftToVanilla() {
        this.surroundings.begin(new PondTerrain().place(MIDDLE, water(FALLING_LEVEL)));
        this.surroundings.flow(MIDDLE.getX(), MIDDLE.getY(), MIDDLE.getZ());
        assertTrue(this.surroundings.isUnsupported());
    }

    @Test
    void waterCarriesABoatOnlyUpToItsSurface() {
        this.surroundings.begin(PondTerrain.pond());
        assertSame(AbstractBoat.Status.IN_WATER, this.statusAt(PondTerrain.SURFACE - 0.01));
        assertEquals(PondTerrain.SURFACE, this.surroundings.waterLevel(), 1.0E-6);
        assertSame(AbstractBoat.Status.IN_AIR, this.statusAt(PondTerrain.SURFACE + 0.01));
    }

    @Test
    void waterAboveABoatIsStillOrFlows() {
        PondTerrain terrain = PondTerrain.pond().fill(new BlockPos(-1, 2, -1), new BlockPos(1, 2, 1), water(0));
        this.surroundings.begin(terrain);
        assertSame(AbstractBoat.Status.UNDER_WATER, this.statusAt(1.0));

        terrain.place(new BlockPos(1, 1, 1), water(1));
        this.surroundings.begin(terrain);
        assertSame(AbstractBoat.Status.UNDER_FLOWING_WATER, this.statusAt(1.0));
    }

    /** It lies on three by three blocks, of which one row is ice. */
    @Test
    void groundSlowsABoatByItsAverageFriction() {
        PondTerrain terrain = new PondTerrain()
                .fill(new BlockPos(-3, 0, -3), new BlockPos(3, 0, 3), Blocks.STONE.defaultBlockState())
                .fill(new BlockPos(-1, 0, -3), new BlockPos(-1, 0, 3), Blocks.ICE.defaultBlockState());
        this.surroundings.begin(terrain);
        assertSame(AbstractBoat.Status.ON_LAND, this.statusAt(1.0));
        float expected = (3 * Blocks.ICE.getFriction() + 6 * Blocks.STONE.getFriction()) / 9;
        assertEquals(expected, this.surroundings.friction(), 1.0E-6);
    }

    @Test
    void aFenceReachesIntoTheBlockAboveIt() {
        this.surroundings.begin(new PondTerrain().place(MIDDLE, Blocks.OAK_FENCE.defaultBlockState()));
        AABB above = new AABB(0.0, 2.1, 0.0, 1.0, 2.9, 1.0);
        assertFalse(this.surroundings.isFree(above));
        assertTrue(this.surroundings.isFree(above.move(0.0, 0.5, 0.0)));
    }

    private AbstractBoat.Status statusAt(double y) {
        return this.surroundings.status(PondTerrain.TRAITS.box(new Vec3(0.5, y, 0.5)));
    }
}
