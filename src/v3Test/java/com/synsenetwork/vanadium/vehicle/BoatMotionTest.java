package com.synsenetwork.vanadium.vehicle;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BoatMotionTest {
    /** More than a boat needs to come to rest. */
    private static final int MANY_TURNS = 300;

    private static final Vec3 PUSH = new Vec3(0.2, 0.0, 0.0);
    private static final double HALF_WIDTH = PondTerrain.TRAITS.width() / 2.0;
    private static final double TOLERANCE = 1.0E-6;

    private final BoatMotion motion = new BoatMotion(PondTerrain.BLOCKS);
    private final PondTerrain terrain = PondTerrain.pond();

    @Test
    void aBoatComesToRestWhereWaterCarriesIt() {
        VehicleTree start = PondTerrain.tree(PondTerrain.AFLOAT.add(0.0, 0.2, 0.0), Vec3.ZERO,
                AbstractBoat.Status.IN_WATER, List.of(PondTerrain.COW));
        VehicleTree end = this.advance(start, PondTerrain.input(Vec3.ZERO), MANY_TURNS);

        assertEquals(PondTerrain.AFLOAT.y, end.pose().position().y, 1.0E-4);
        assertEquals(PondTerrain.AFLOAT.x, end.pose().position().x);
        assertEquals(0.0, end.pose().velocity().y, 1.0E-4);
        assertEquals(MANY_TURNS, end.lastTurn());
    }

    /** The input still says so in the turn after it. */
    @Test
    void aPushCountsOnce() {
        VehicleInput pushed = PondTerrain.input(PUSH);
        VehicleTree first = this.advance(PondTerrain.afloat(PondTerrain.COW), pushed, 1);
        assertEquals(PUSH, first.impulse());
        assertEquals(0.2 * 0.9, first.pose().velocity().x, TOLERANCE);
        assertEquals(PondTerrain.AFLOAT.x + 0.2 * 0.9, first.pose().position().x, TOLERANCE);

        VehicleTree second = this.advance(first, pushed, 1);
        assertEquals(0.2 * 0.9 * 0.9, second.pose().velocity().x, TOLERANCE);
    }

    @Test
    void flowingWaterTakesABoatAlong() {
        for (int x = -4; x <= 3; x++) {
            BlockState water = Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, x + 4);
            this.terrain.fill(new BlockPos(x, 1, -8), new BlockPos(x, 1, 8), water);
        }
        VehicleTree end = this.advance(PondTerrain.afloat(PondTerrain.COW), PondTerrain.input(Vec3.ZERO), 20);
        assertTrue(end.pose().position().x > PondTerrain.AFLOAT.x + 0.1);
        assertEquals(PondTerrain.AFLOAT.z, end.pose().position().z, TOLERANCE);
    }

    @Test
    void aWallStopsABoat() {
        this.terrain.fill(new BlockPos(3, 1, -4), new BlockPos(3, 4, 4), Blocks.STONE.defaultBlockState());
        VehicleTree end = this.advance(PondTerrain.afloat(PondTerrain.COW),
                PondTerrain.input(new Vec3(0.5, 0.0, 0.0)), MANY_TURNS);
        assertEquals(3.0 - HALF_WIDTH, end.pose().position().x, TOLERANCE);
        assertEquals(0.0, end.pose().velocity().x);
    }

    /** It goes on along the side that is free. */
    @Test
    void anotherEntityStopsABoatOnOneAxis() {
        AABB other = new AABB(2.0, 1.0, -8.0, 3.0, 3.0, 8.0);
        VehicleInput input = new VehicleInput(new Vec3(0.3, 0.0, 0.1), PondTerrain.input(Vec3.ZERO).region(),
                List.of(other));
        VehicleTree end = this.advance(PondTerrain.afloat(PondTerrain.COW), input, MANY_TURNS);
        assertEquals(2.0 - HALF_WIDTH, end.pose().position().x, TOLERANCE);
        assertTrue(end.pose().position().z > PondTerrain.AFLOAT.z + 0.5);
    }

    /** Vanilla lifts it to the surface at once, which ends its fall. */
    @Test
    void aFallEndsOnTheWater() {
        VehicleTree tree = PondTerrain.tree(new Vec3(0.5, 4.0, 0.5), Vec3.ZERO, AbstractBoat.Status.IN_AIR,
                List.of(PondTerrain.COW));
        double fallen = 0.0;
        for (int turn = 0; tree.pose().status() == AbstractBoat.Status.IN_AIR; turn++) {
            assertTrue(turn < MANY_TURNS, "it never came to the water");
            fallen = tree.pose().fallDistance();
            tree = this.advance(tree, PondTerrain.input(Vec3.ZERO), 1);
        }

        assertTrue(fallen > 0.5);
        assertSame(AbstractBoat.Status.IN_WATER, tree.pose().status());
        assertEquals(0.0, tree.pose().fallDistance());
        assertEquals(0.0, Math.abs(tree.pose().velocity().y));
        // Its top was above the water's block already, where vanilla finds no water and takes the block's border.
        assertEquals(2.0 - PondTerrain.TRAITS.height() + 0.101, tree.pose().position().y, TOLERANCE);
    }

    @Test
    void vanillaGetsWhatATurnCannotDo() {
        this.assertHandedBackBeside(new BlockPos(1, 1, 0), Blocks.LAVA.defaultBlockState());
        this.assertHandedBackBeside(new BlockPos(1, 2, 0), Blocks.COBWEB.defaultBlockState());
        this.assertHandedBackBeside(new BlockPos(0, 2, 0), Blocks.LILY_PAD.defaultBlockState());
        this.assertHandedBackBeside(new BlockPos(0, 1, 0), Blocks.BUBBLE_COLUMN.defaultBlockState());
    }

    private void assertHandedBackBeside(BlockPos pos, BlockState state) {
        PondTerrain terrain = PondTerrain.pond().place(pos, state);
        VehicleTree before = PondTerrain.afloat(PondTerrain.COW);
        VehicleTree after = this.motion.advance(before, PondTerrain.input(PUSH), terrain, 1);
        assertEquals(before.handBack(), after, () -> "a boat in " + state);
    }

    @Test
    void sinkingAndSpeedingBoatsAreVanillas() {
        VehicleTree fast = PondTerrain.afloat(PondTerrain.COW);
        assertEquals(fast.handBack(),
                this.motion.advance(fast, PondTerrain.input(new Vec3(2.0, 0.0, 0.0)), this.terrain, 1));

        this.terrain.fill(new BlockPos(-2, 2, -2), new BlockPos(2, 3, 2), Blocks.WATER.defaultBlockState());
        VehicleTree sunken = PondTerrain.afloat(PondTerrain.COW);
        assertEquals(sunken.handBack(),
                this.motion.advance(sunken, PondTerrain.input(Vec3.ZERO), this.terrain, 1));
    }

    @Test
    void aTurnWaitsForTerrainAndForTheServerThread() {
        VehicleTree start = PondTerrain.afloat(PondTerrain.COW);
        VehicleInput narrow = new VehicleInput(PUSH, PondTerrain.TRAITS.box(PondTerrain.AFLOAT).inflate(0.01),
                List.of());
        assertNull(this.motion.advance(start, narrow, this.terrain, 1));

        // The boat is across the border of this section and the next.
        this.terrain.takeAway(SectionPos.of(-1, 0, 0));
        assertNull(this.motion.advance(start, PondTerrain.input(Vec3.ZERO), this.terrain, 1));
        // What the last turn lacked doesn't stop the next one.
        assertNotNull(this.motion.advance(start, PondTerrain.input(Vec3.ZERO), PondTerrain.pond(), 1));
    }

    /** Two animals face each other, the first one in front. */
    @Test
    void ridersKeepTheirOrderAndMoveWithTheBoat() {
        VehicleTree tree = this.advance(PondTerrain.afloat(PondTerrain.COW, PondTerrain.PIG),
                PondTerrain.input(PUSH), 10);
        assertFalse(tree.handedBack());
        assertEquals(List.of(PondTerrain.COW, PondTerrain.PIG), tree.riders());
        assertTrue(tree.pose().position().x > PondTerrain.AFLOAT.x + 0.5);

        this.assertSeat(tree, 0, 0.4, 90.0F);
        this.assertSeat(tree, 1, -0.4, 270.0F);
    }

    /** A boat that heads for z + has no yaw, and its seats are along that axis. */
    private void assertSeat(VehicleTree tree, int index, double forwards, float yRot) {
        Vec3 offset = tree.seats().get(index).position().subtract(tree.pose().position());
        assertEquals(0.0, offset.x, TOLERANCE);
        assertEquals(PondTerrain.TRAITS.rideHeight(), offset.y, TOLERANCE);
        assertEquals(forwards, offset.z, TOLERANCE);
        assertEquals(yRot, tree.seats().get(index).yRot());
    }

    private VehicleTree advance(VehicleTree tree, VehicleInput input, int turns) {
        for (int i = 0; i < turns; i++) {
            tree = Objects.requireNonNull(this.motion.advance(tree, input, this.terrain, tree.lastTurn() + 1),
                    "a turn has to wait");
            assertFalse(tree.handedBack(), "vanilla gets the boat");
        }
        return tree;
    }
}
