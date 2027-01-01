package com.synsenetwork.vanadium.fluid;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Each expected block is what vanilla's {@code FlowingFluid} gives for the same terrain. */
final class FlowSolverTest {
    /** At the corner of a section, so that most flows look into others, and at negative coordinates. */
    private static final BlockPos SPOT = new BlockPos(-16, 64, -32);

    private final FlowWorld world = new FlowWorld();

    private static Flow flow(BlockPos pos, Fluid type) {
        return new Flow(pos.asLong(), type, 0);
    }

    private SolvedFlows solve(Flow... flows) {
        return Objects.requireNonNull(new FlowSolver(flows, FlowWorld.RULES, this.world, FlowWorld.MIN_Y,
                FlowWorld.MAX_Y).solve());
    }

    /** All changes of a result, in order. */
    private static Map<BlockPos, FluidState> edits(SolvedFlows solved) {
        Map<BlockPos, FluidState> edits = new LinkedHashMap<>();
        for (int i = 0; i < solved.edits().length; i++) {
            edits.put(BlockPos.of(solved.editPositions()[i]),
                    FluidMaterials.stateOf(solved.edits()[i] & FluidMaterials.FLUID));
        }
        return edits;
    }

    private static BlockState water(int level) {
        return Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, level);
    }

    private void buildFloor(int radius) {
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                this.world.place(SPOT.offset(x, -1, z), Blocks.STONE);
            }
        }
    }

    @Test
    void aSourceOnAFloorSpreadsToAllSides() {
        this.buildFloor(7);
        this.world.place(SPOT, Blocks.WATER);

        FluidState spread = Fluids.WATER.getFlowing(7, false);
        assertEquals(Map.of(SPOT.north(), spread, SPOT.south(), spread, SPOT.west(), spread, SPOT.east(), spread),
                edits(this.solve(flow(SPOT, Fluids.WATER))));
    }

    /** Water looks five blocks far for a hole, and lava in the Overworld three. */
    @Test
    void aFlowTakesTheShortestWayToAHole() {
        this.buildFloor(7);
        this.world.place(SPOT.offset(3, -1, 2), Blocks.AIR);
        this.world.place(SPOT.offset(-5, -1, 1), Blocks.AIR);
        this.world.place(SPOT, Blocks.WATER);

        FluidState water = Fluids.WATER.getFlowing(7, false);
        assertEquals(Map.of(SPOT.east(), water, SPOT.south(), water), edits(this.solve(flow(SPOT, Fluids.WATER))));

        this.world.place(SPOT, Blocks.LAVA);
        FluidState lava = Fluids.LAVA.getFlowing(6, false);
        assertEquals(Map.of(SPOT.north(), lava, SPOT.south(), lava, SPOT.west(), lava, SPOT.east(), lava),
                edits(this.solve(flow(SPOT, Fluids.LAVA))));

        this.world.place(SPOT.offset(0, -1, -3), Blocks.AIR);
        assertEquals(Map.of(SPOT.north(), lava), edits(this.solve(flow(SPOT, Fluids.LAVA))));
    }

    @Test
    void aFlowFallsBeforeItSpreads() {
        this.world.place(SPOT, Blocks.WATER);
        assertEquals(Map.of(SPOT.below(), Fluids.WATER.getFlowing(8, true)),
                edits(this.solve(flow(SPOT, Fluids.WATER))));

        // Three sources beside it also feed the sides.
        this.world.place(SPOT.north(), Blocks.WATER);
        this.world.place(SPOT.south(), Blocks.WATER);
        this.world.place(SPOT.west(), Blocks.WATER);
        assertEquals(Map.of(SPOT.below(), Fluids.WATER.getFlowing(8, true),
                        SPOT.east(), Fluids.WATER.getFlowing(7, false)),
                edits(this.solve(flow(SPOT, Fluids.WATER))));
    }

    @Test
    void aFlowWithoutASourceDriesUp() {
        this.buildFloor(7);
        this.world.place(SPOT, water(3));

        SolvedFlows solved = this.solve(flow(SPOT, Fluids.FLOWING_WATER));
        assertEquals(Map.of(SPOT, Fluids.EMPTY.defaultFluidState()), edits(solved));
        assertEquals(SolvedFlows.OWN, solved.edits()[0] >> SolvedFlows.DIRECTION_SHIFT);
    }

    @Test
    void twoSourcesMakeAThirdOnSolidGroundOnly() {
        this.world.buildChannel(SPOT, 3);
        this.world.place(SPOT, Blocks.WATER);
        this.world.place(SPOT.east(2), Blocks.WATER);
        this.world.place(SPOT.east(), water(1));
        assertEquals(Map.of(SPOT.east(), Fluids.WATER.getSource(false)),
                edits(this.solve(flow(SPOT.east(), Fluids.FLOWING_WATER))));

        this.world.place(SPOT.east().below(), Blocks.AIR);
        assertEquals(Map.of(SPOT.east().below(), Fluids.WATER.getFlowing(8, true)),
                edits(this.solve(flow(SPOT.east(), Fluids.FLOWING_WATER))));
    }

    /** A tick for what was there before. Vanilla also ignores it. */
    @Test
    void aTickOfAnotherFluidDoesNothing() {
        this.buildFloor(7);
        this.world.place(SPOT, Blocks.WATER);
        assertEquals(Map.of(), edits(this.solve(flow(SPOT, Fluids.FLOWING_WATER), flow(SPOT, Fluids.LAVA))));
    }

    @Test
    void aFlowSeesTheChangesOfTheOnesBeforeIt() {
        this.world.buildChannel(SPOT, 4);
        this.world.place(SPOT, Blocks.WATER);
        SolvedFlows solved = this.solve(flow(SPOT, Fluids.WATER), flow(SPOT.east(), Fluids.FLOWING_WATER),
                flow(SPOT.east(2), Fluids.FLOWING_WATER));

        assertEquals(3, solved.count());
        assertEquals(Map.of(SPOT.east(), Fluids.WATER.getFlowing(7, false),
                SPOT.east(2), Fluids.WATER.getFlowing(6, false),
                SPOT.east(3), Fluids.WATER.getFlowing(5, false)), edits(solved));
        assertTrue(solved.isCurrent(0, this.world));
        assertFalse(solved.isCurrent(1, this.world), "the change that it depends on isn't installed");
        this.world.place(SPOT.east(), water(1));
        assertTrue(solved.isCurrent(1, this.world));
    }

    /** What a slab does with a source is its own affair, so the flow behind it has to wait. */
    @Test
    void nothingIsSolvedBehindABlockThatTakesWater() {
        BlockPos slab = SPOT.east();
        this.world.buildChannel(SPOT, 4);
        this.world.place(SPOT, Blocks.WATER);
        this.world.place(SPOT.east(2), Blocks.WATER);
        this.world.place(slab, Blocks.STONE_SLAB);
        SolvedFlows solved = this.solve(flow(SPOT, Fluids.WATER), flow(SPOT.east(2), Fluids.WATER));

        // Both sources reach over the slab, whose sides are open at the top.
        assertEquals(Map.of(slab, Fluids.WATER.getSource(false)), edits(solved));
        assertEquals(1, solved.count());
        assertFalse(solved.nextIsMinecrafts());
    }

    @Test
    void lavaThatFallsOnWaterEndsTheTurn() {
        this.world.place(SPOT, Blocks.LAVA);
        this.world.place(SPOT.below(), Blocks.WATER);
        SolvedFlows solved = this.solve(flow(SPOT, Fluids.LAVA), flow(SPOT.below(), Fluids.WATER));
        assertEquals(Map.of(SPOT.below(), Fluids.LAVA.getFlowing(8, true)), edits(solved));
        assertEquals(1, solved.count());
    }

    /** The shape of scaffolding depends on who asks, so only Minecraft can tell. */
    @Test
    void aFlowIntoScaffoldingIsMinecrafts() {
        this.buildFloor(7);
        BlockPos other = SPOT.offset(3, 5, 3);
        this.world.place(other, Blocks.WATER);
        this.world.place(SPOT.east(), Blocks.SCAFFOLDING);
        this.world.place(SPOT, Blocks.WATER);
        SolvedFlows solved = this.solve(flow(SPOT, Fluids.WATER), flow(other, Fluids.WATER));
        assertEquals(0, solved.count());
        assertTrue(solved.nextIsMinecrafts());
    }

    @Test
    void nothingFallsOutOfTheWorld() {
        BlockPos lowest = SPOT.atY(FlowWorld.MIN_Y);
        this.world.place(lowest, Blocks.WATER);
        SolvedFlows solved = this.solve(flow(lowest, Fluids.WATER));
        assertEquals(Map.of(), edits(solved));
        assertTrue(solved.isCurrent(0, this.world));
    }

    @Test
    void missingTerrainGivesNoResult() {
        this.buildFloor(7);
        this.world.place(SPOT, Blocks.WATER);
        this.world.hide(SectionPos.of(SPOT.west()));
        assertNull(new FlowSolver(new Flow[] {flow(SPOT, Fluids.WATER)}, FlowWorld.RULES, this.world,
                FlowWorld.MIN_Y, FlowWorld.MAX_Y).solve());
    }

    @Test
    void shapesCloseTheWayAsInVanilla() {
        Direction east = Direction.EAST;
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState lower = Blocks.STONE_SLAB.defaultBlockState();
        BlockState upper = lower.setValue(SlabBlock.TYPE, SlabType.TOP);
        BlockState stairs = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, east)
                .setValue(StairBlock.HALF, Half.BOTTOM);

        assertFalse(areClosed(air, air, east));
        assertTrue(areClosed(air, Blocks.STONE.defaultBlockState(), east));
        assertFalse(areClosed(lower, air, east));
        assertFalse(areClosed(lower, lower, east));
        assertTrue(areClosed(lower, upper, east), "two halves leave no gap");
        assertTrue(areClosed(lower, air, Direction.DOWN));
        assertFalse(areClosed(upper, air, Direction.DOWN));
        assertTrue(areClosed(stairs, air, east));
        assertFalse(areClosed(stairs, air, Direction.WEST));
        assertTrue(areClosed(air, stairs, Direction.WEST));
        assertFalse(areClosed(Blocks.OAK_FENCE.defaultBlockState(), air, Direction.UP), "a fence has gaps beside it");
    }

    private static boolean areClosed(BlockState from, BlockState to, Direction direction) {
        return FlowWorld.MATERIALS.areClosed(Block.getId(from), Block.getId(to), direction.ordinal());
    }

    @Test
    void everyFluidBlockComesBackFromItsBits() {
        for (Block liquid : List.of(Blocks.WATER, Blocks.LAVA)) {
            // The higher levels look like the one that falls, and nothing makes them.
            for (int level = 0; level <= 8; level++) {
                BlockState state = liquid.defaultBlockState().setValue(LiquidBlock.LEVEL, level);
                int fluid = FlowWorld.MATERIALS.traits(Block.getId(state)) & FluidMaterials.FLUID;
                assertEquals(state.getFluidState(), FluidMaterials.stateOf(fluid));
                assertEquals(Block.getId(state), FlowWorld.MATERIALS.blockOf(fluid));
            }
        }
    }
}
