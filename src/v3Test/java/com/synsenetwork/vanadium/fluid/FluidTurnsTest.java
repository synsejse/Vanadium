package com.synsenetwork.vanadium.fluid;

import com.synsenetwork.vanadium.fluid.FlowRules.Spread;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. Nothing is due before {@link #runScheduled} says so. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class FluidTurnsTest {
    private static final int WORKERS = 2;
    private static final int CAPACITY = 128;

    /** Water gets seven blocks far from its source. */
    private static final int WET = 8;
    private static final int LENGTH = WET + 2;

    /** The fourth block of its channel is in the next chunk. */
    private static final BlockPos BORDER = new BlockPos(-3, 64, 5);

    /** In another section, and out of reach of the other channel. */
    private static final BlockPos FAR = new BlockPos(64, 64, 5);

    /** Of a channel in the same sections as the first, and out of its reach. */
    private static final BlockPos ABOVE = BORDER.above(3);

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, CAPACITY, 1, (_, thrown) -> this.failure.set(thrown));
    private final FlowWorld world = new FlowWorld();
    private final FluidTurns fluids = new FluidTurns(this.world, new FlowSolvers(new Publications(WORKERS + 1, 8, 16),
            WORKERS, (_, _) -> this.world, FlowWorld.MIN_Y, FlowWorld.MAX_Y), this.pool);

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.fluids.close();
        this.pool.close();
        assertNull(this.failure.get());
    }

    /** Holds the turns of this section, before the host can see their result. */
    private void hold(BlockPos pos) {
        long section = SectionPos.asLong(pos);
        this.fluids.setGate(solved -> {
            if (solved == section) {
                this.held.countDown();
                Threads.await(this.release);
            }
        });
    }

    /** Lets everything flow that is scheduled, as at the end of a few ticks. */
    private void runScheduled() {
        for (Map.Entry<BlockPos, Fluid> tick : this.world.takeScheduled().entrySet()) {
            if (this.world.get(tick.getKey()).getFluidState().is(tick.getValue())) {
                assertTrue(this.fluids.defer(tick.getKey(), tick.getValue()));
            }
        }
        this.fluids.pump();
    }

    /** Goes on until nothing flows any more. */
    private void settle() {
        Threads.await(() -> {
            this.runScheduled();
            return this.fluids.isIdle() && !this.world.hasScheduled();
        }, () -> "the water doesn't come to rest: " + this.fluids.progress());
    }

    /** Builds a channel and puts a source into its first block. */
    private void startFlow(BlockPos first) {
        this.world.buildChannel(first, LENGTH);
        this.world.takeScheduled();
        this.world.place(first, Blocks.WATER);
    }

    private boolean isFull(BlockPos first) {
        for (int x = 0; x < LENGTH; x++) {
            BlockState expected = x < WET
                    ? Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, x)
                    : Blocks.AIR.defaultBlockState();
            if (this.world.get(first.east(x)) != expected) {
                return false;
            }
        }
        return true;
    }

    private List<SavedTick<Fluid>> packed(BlockPos pos) {
        List<SavedTick<Fluid>> ticks = new ArrayList<>();
        this.fluids.packFlows(ChunkPos.containing(pos), ticks);
        return ticks;
    }

    @Test
    void turnsFillAChannelAcrossAChunkBorder() {
        this.startFlow(BORDER);
        this.settle();
        assertTrue(this.isFull(BORDER));
        assertEquals(0, this.fluids.progress().handedBack());
    }

    /** All in one section, where each flow sees the changes of those before it. */
    @Test
    void turnsEmptyAChannelWithoutASource() {
        this.startFlow(FAR);
        this.settle();
        assertTrue(this.isFull(FAR));

        this.world.place(FAR, Blocks.AIR);
        this.settle();
        for (int x = 0; x < LENGTH; x++) {
            assertTrue(this.world.get(FAR.east(x)).isAir(), "water stayed without its source");
        }
        assertEquals(0, this.fluids.progress().refused());
        assertEquals(0, this.fluids.progress().solvedByHost());
        assertEquals(0, this.fluids.progress().handedBack());
    }

    @Test
    void aHeldFlowDelaysNoOther() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);

        this.startFlow(FAR);
        Threads.await(() -> {
            this.runScheduled();
            return this.isFull(FAR);
        }, "the other channel waits for the held one");
        assertTrue(this.world.get(BORDER.east()).isAir(), "a flow was installed before its turn was done");

        this.release.countDown();
        this.settle();
        assertTrue(this.isFull(BORDER));
    }

    @Test
    void aBlockThatCameIntoTheWayRefusesTheFlow() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);

        this.world.place(BORDER.east(), Blocks.STONE);
        this.release.countDown();
        this.settle();
        assertTrue(this.world.get(BORDER.east()).is(Blocks.STONE), "water replaced a stone");
        assertTrue(this.fluids.progress().refused() > 0);

        this.world.place(BORDER.east(), Blocks.AIR);
        this.settle();
        assertTrue(this.isFull(BORDER));
    }

    @Test
    void aBlockIsWashedAwayOnce() {
        this.world.buildChannel(BORDER, LENGTH);
        this.world.place(BORDER.east(2), Blocks.WALL_TORCH);
        this.world.takeScheduled();
        this.world.place(BORDER, Blocks.WATER);
        this.settle();
        assertTrue(this.isFull(BORDER));
        assertEquals(1, this.world.washedAway());
    }

    /** The turn stops at the slab, and the flows after it go on from what has become of it. */
    @Test
    void waterFillsASlabBetweenTwoSources() {
        int length = 3;
        this.world.buildChannel(BORDER, length);
        this.world.place(BORDER.east(), Blocks.STONE_SLAB);
        this.world.takeScheduled();
        this.world.place(BORDER, Blocks.WATER);
        this.world.place(BORDER.east(2), Blocks.WATER);
        this.settle();
        assertTrue(this.world.get(BORDER.east()).getValue(BlockStateProperties.WATERLOGGED));
    }

    @Test
    void aRefusedFlowIsMinecraftsInTheEnd() {
        this.startFlow(BORDER);
        this.world.takeScheduled();
        // Changes the source's surroundings between each solution and its installation.
        this.fluids.defer(BORDER, Fluids.WATER);
        this.fluids.pump();
        for (int refusals = 1; refusals <= FluidTurns.MAX_REFUSALS; refusals++) {
            long solved = refusals;
            Threads.await(() -> this.fluids.progress().solvedByTurns() >= solved, "a flow was not solved");
            this.world.place(BORDER.east(), refusals % 2 == 0 ? Blocks.AIR : Blocks.STONE);
            long refused = refusals;
            Threads.await(() -> {
                this.fluids.pump();
                return this.fluids.progress().refused() >= refused;
            }, "a stale flow was not refused");
        }
        assertEquals(List.of(BORDER), this.world.ticked());
        assertEquals(1, this.fluids.progress().solvedByHost());
        assertTrue(this.fluids.isIdle());
    }

    @Test
    void whatNoTurnCanTellIsMinecraftsAndTheRestGoesOn() {
        this.startFlow(BORDER);
        this.world.place(BORDER.east(), Blocks.SCAFFOLDING);
        this.startFlow(BORDER.above(3));
        this.world.takeScheduled();
        this.fluids.defer(BORDER, Fluids.WATER);
        this.fluids.defer(BORDER.above(3), Fluids.WATER);
        this.settle();
        assertEquals(List.of(BORDER), this.world.ticked());
        assertTrue(this.isFull(BORDER.above(3)));
    }

    @Test
    void aFailedHostTickLeavesTheSectionsOtherFlowsInPlace() {
        this.world.setRules(new FlowRules(FlowWorld.MATERIALS,
                new Spread(1, FlowSolver.MAX_SLOPE_DISTANCE + 1, true), FlowWorld.RULES.lava()));
        this.fluids.defer(BORDER, Fluids.WATER);
        this.fluids.defer(BORDER.above(), Fluids.WATER);
        this.world.failNextTick();
        assertThrows(IllegalStateException.class, this.fluids::pump);
        assertTrue(this.fluids.hasFlows(ChunkPos.pack(BORDER)));

        this.settle();
        assertEquals(List.of(BORDER, BORDER.above()), this.world.ticked());
    }

    @Test
    void rulesThatChangeDuringATurnRefuseIt() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);

        this.world.setRules(new FlowRules(FlowWorld.MATERIALS, new Spread(4, 4, true), FlowWorld.RULES.lava()));
        this.release.countDown();
        this.settle();
        assertEquals(1, this.fluids.progress().refused());
        assertEquals(4, this.world.get(BORDER.east()).getFluidState().getAmount());
        assertTrue(this.world.get(BORDER.east(2)).isAir());
    }

    @Test
    void aSaveHasTheFlowsThatWait() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);
        // One of the section's, which has no turn yet.
        this.world.place(BORDER.above(), Blocks.WATER);
        this.fluids.defer(BORDER.above(), Fluids.WATER);

        List<SavedTick<Fluid>> ticks = this.packed(BORDER);
        assertEquals(List.of(BORDER, BORDER.above()), ticks.stream().map(SavedTick::pos).toList());
        assertTrue(ticks.stream().allMatch(tick -> tick.type() == Fluids.WATER));
        assertTrue(this.packed(FAR).isEmpty());
    }

    /** Vanilla would run both after loading, though its queue never has two for one block and fluid. */
    @Test
    void aSaveHasOneTickForEachBlockAndFluid() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);
        // Due again while the turn is held.
        this.fluids.defer(BORDER, Fluids.WATER);

        SavedTick<Fluid> later = new SavedTick<>(Fluids.WATER, BORDER, 5, TickPriority.NORMAL);
        SavedTick<Fluid> otherFluid = new SavedTick<>(Fluids.FLOWING_WATER, BORDER, 5, TickPriority.NORMAL);
        SavedTick<Fluid> otherBlock = new SavedTick<>(Fluids.WATER, BORDER.west(), 5, TickPriority.NORMAL);
        List<SavedTick<Fluid>> ticks = new ArrayList<>(List.of(later, otherFluid, otherBlock));
        this.fluids.packFlows(ChunkPos.containing(BORDER), ticks);
        SavedTick<Fluid> first = new SavedTick<>(Fluids.WATER, BORDER, 0, TickPriority.NORMAL);
        assertEquals(List.of(first, otherFluid, otherBlock), ticks);
    }

    @Test
    void flowsInTheLowestAndHighestSectionAreFound() {
        BlockPos lowest = new BlockPos(-1, FlowWorld.MIN_Y, -1);
        BlockPos highest = new BlockPos(-1, FlowWorld.MAX_Y, -1);
        long chunk = ChunkPos.pack(lowest);
        assertFalse(this.fluids.defer(lowest.below(), Fluids.WATER), "no save would have the flow");
        assertFalse(this.fluids.defer(highest.above(), Fluids.WATER), "no save would have the flow");

        for (BlockPos pos : List.of(lowest, highest)) {
            assertTrue(this.fluids.defer(pos, Fluids.WATER));
            assertTrue(this.fluids.hasFlows(chunk));
            assertFalse(this.fluids.hasFlows(ChunkPos.pack(pos.east())));
            assertEquals(List.of(pos), this.packed(pos).stream().map(SavedTick::pos).toList());
            this.fluids.unload(chunk);
            assertTrue(this.fluids.isIdle());
        }
    }

    @Test
    void aClearedFlowIsGoneAndTheOthersOfItsTurnGoOn() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.startFlow(ABOVE);
        this.world.takeScheduled();
        this.fluids.defer(BORDER, Fluids.WATER);
        this.fluids.defer(ABOVE, Fluids.WATER);
        this.fluids.pump();
        Threads.await(this.held);

        this.fluids.clear(new BoundingBox(BORDER));
        assertEquals(List.of(ABOVE), this.packed(BORDER).stream().map(SavedTick::pos).toList());

        this.release.countDown();
        this.settle();
        assertTrue(this.world.get(BORDER.east()).isAir(), "a cleared flow moved water");
        assertTrue(this.isFull(ABOVE));
        assertEquals(0, this.fluids.progress().handedBack());

        // Nothing keeps the same block from flowing later.
        this.fluids.defer(BORDER, Fluids.WATER);
        this.settle();
        assertTrue(this.isFull(BORDER));
    }

    @Test
    void clearingTakesWaitingFlowsOnlyInTheArea() {
        this.fluids.defer(BORDER, Fluids.WATER);
        this.fluids.defer(ABOVE, Fluids.WATER);
        this.fluids.defer(FAR, Fluids.WATER);

        this.fluids.clear(new BoundingBox(-16, FlowWorld.MIN_Y, 0, 15, BORDER.getY(), 15));
        assertEquals(List.of(ABOVE), this.packed(ABOVE).stream().map(SavedTick::pos).toList());
        assertEquals(1, this.packed(FAR).size());

        this.fluids.clear(new BoundingBox(ABOVE));
        this.fluids.clear(new BoundingBox(FAR));
        assertTrue(this.fluids.isIdle());
    }

    /** The turn has no flow in the area, so its result still counts. */
    @Test
    void clearingBesideAHeldFlowLeavesItsTurn() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);

        this.fluids.clear(new BoundingBox(ABOVE));
        this.release.countDown();
        Threads.await(() -> {
            this.fluids.pump();
            return this.fluids.progress().installedFromTurns() == 1;
        }, "the held flow was not installed");
        assertEquals(1, this.fluids.progress().solvedByTurns());
        assertEquals(1, this.world.get(BORDER.east()).getValue(LiquidBlock.LEVEL));
    }

    @Test
    void aCopyHasTheFlowsFirstAndLeavesThem() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);
        this.fluids.defer(ABOVE, Fluids.WATER);
        this.fluids.defer(FAR, Fluids.WATER);

        long order = 10;
        ScheduledTick<Fluid> later = new ScheduledTick<>(Fluids.WATER, BORDER, FlowWorld.GAME_TIME + 5, order);
        List<ScheduledTick<Fluid>> ticks = new ArrayList<>(List.of(later));
        this.fluids.copyFlows(BoundingBox.fromCorners(BORDER, ABOVE), ticks);
        ScheduledTick<Fluid> first = new ScheduledTick<>(Fluids.WATER, BORDER, FlowWorld.GAME_TIME, order - 2);
        ScheduledTick<Fluid> waiting = new ScheduledTick<>(Fluids.WATER, ABOVE, FlowWorld.GAME_TIME, order - 1);
        assertEquals(List.of(first, waiting, later), ticks);
        assertEquals(2, this.packed(BORDER).size());

        List<ScheduledTick<Fluid>> none = new ArrayList<>();
        this.fluids.copyFlows(new BoundingBox(BORDER.west()), none);
        assertTrue(none.isEmpty());
    }

    @Test
    void aChunkThatGoesTakesItsFlowsAlong() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);
        long chunk = ChunkPos.pack(BORDER);
        assertTrue(this.fluids.hasFlows(chunk));

        this.fluids.unload(chunk);
        assertFalse(this.fluids.hasFlows(chunk));
        assertTrue(this.fluids.isIdle());
        assertTrue(this.packed(BORDER).isEmpty(), "the flow would be saved twice");

        // The old result counts for nothing, and the tick that Minecraft got does the same again.
        this.release.countDown();
        Threads.await(() -> this.fluids.progress().solvedByTurns() > 0, "the held turn did not end");
        this.fluids.pump();
        assertTrue(this.world.get(BORDER.east()).isAir());
        assertEquals(Map.of(BORDER, Fluids.WATER), this.world.takeScheduled());
    }

    @Test
    void aFlowInAChunkThatStoppedTickingIsScheduledAgain() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);

        this.world.stopTicking(ChunkPos.containing(BORDER));
        this.release.countDown();
        Threads.await(() -> {
            this.fluids.pump();
            return this.fluids.isIdle();
        }, "the flow was not handed back");
        assertTrue(this.world.get(BORDER.east()).isAir());
        assertEquals(Map.of(BORDER, Fluids.WATER), this.world.takeScheduled());
    }

    @Test
    void closingGivesBackEveryFlowAndWaitsForNone() {
        this.hold(BORDER);
        this.startFlow(BORDER);
        this.runScheduled();
        Threads.await(this.held);
        this.world.place(FAR, Blocks.WATER);
        this.world.takeScheduled();
        this.fluids.defer(FAR, Fluids.WATER);

        this.fluids.close();
        assertEquals(Map.of(BORDER, Fluids.WATER, FAR, Fluids.WATER), this.world.takeScheduled());
        assertFalse(this.fluids.defer(FAR, Fluids.WATER), "a closed level's fluids are vanilla's");
    }

    @Test
    void missingTerrainOnlyDelaysAFlow() {
        this.world.hide(SectionPos.of(BORDER));
        this.startFlow(BORDER);
        this.runScheduled();
        this.startFlow(FAR);
        Threads.await(() -> {
            this.runScheduled();
            return this.isFull(FAR);
        }, "the other channel waits for the terrain of the first");
        assertTrue(this.world.get(BORDER.east()).isAir());

        // The real view signals the turns that wait for a section.
        this.world.hide(null);
        this.pool.signalAll();
        this.settle();
        assertTrue(this.isFull(BORDER));
    }

    @Test
    void withoutRoomForATurnAFlowWaits() {
        TurnHandle first = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> {
        }));
        @Nullable TurnHandle last;
        do {
            last = this.pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> {
            });
        } while (last != null);

        this.startFlow(BORDER);
        this.runScheduled();
        assertEquals(1, this.packed(BORDER).size());
        assertEquals(0, this.fluids.progress().solvedByTurns());

        first.retire();
        this.settle();
        assertTrue(this.isFull(BORDER));
    }
}
