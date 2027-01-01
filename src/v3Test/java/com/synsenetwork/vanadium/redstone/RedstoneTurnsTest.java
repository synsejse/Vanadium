package com.synsenetwork.vanadium.redstone;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Circuits from the note to the live wires, without a level. That the mixins connect them is for the live suite. */
@Timeout(60)
final class RedstoneTurnsTest {
    private static final int WORKERS = 2;
    private static final int MAX_WIRES = 1024;
    private static final int Y = 60;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 1024, 1,
            (_, thrown) -> this.failure.compareAndSet(null, thrown));
    private final CountDownLatch workersReleased = new CountDownLatch(1);
    private final WireWorld world = new WireWorld();
    private RedstoneTurns turns = this.connect(MAX_WIRES);

    @AfterEach
    void endTurns() {
        this.workersReleased.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private RedstoneTurns connect(int maxWires) {
        RedstoneTurns connected = new RedstoneTurns(this.world, this.pool, maxWires);
        this.world.connect(connected);
        return connected;
    }

    /** Keeps so many workers inside a turn until {@link #workersReleased} opens. */
    private void holdWorkers(int count) {
        CountDownLatch held = new CountDownLatch(count);
        for (int i = 0; i < count; i++) {
            TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, i, (_, _) -> {
                held.countDown();
                Threads.await(this.workersReleased);
            });
            assertNotNull(handle);
            handle.signal();
        }
        Threads.await(held);
    }

    /** The wires of a chunk that would be saved as scheduled ticks. */
    private List<BlockPos> pending(ChunkPos chunk) {
        List<SavedTick<Block>> packed = new ArrayList<>();
        this.turns.packNoted(chunk, packed);
        return packed.stream().map(SavedTick::pos).toList();
    }

    private void settle() {
        Threads.await(() -> {
            this.turns.pump();
            return this.turns.isIdle();
        }, "the circuits never came to rest");
        this.world.checkSettled();
    }

    private static BlockPos at(int x, int z) {
        return new BlockPos(x, Y, z);
    }

    private void placeLine(int fromX, int toX, int z) {
        for (int x = fromX; x <= toX; x++) {
            this.world.placeWire(at(x, z));
        }
        this.settle();
    }

    private void checkLine(int fromX, int toX, int z, int firstPower) {
        for (int x = fromX; x <= toX; x++) {
            assertEquals(Math.max(0, firstPower - (x - fromX)), this.world.power(at(x, z)), "at x " + x);
        }
    }

    @Test
    void powerFadesAcrossChunkBordersAtNegativeCoordinates() {
        this.placeLine(-20, 4, -17);
        this.world.setSignal(at(-20, -17), 15);
        assertEquals(0, this.world.power(at(-20, -17)), "a wire changed before its turn");
        this.settle();
        this.checkLine(-20, 4, -17, 15);
        assertTrue(this.turns.progress().solvedByTurns() > 0);
        assertEquals(0, this.turns.progress().solvedByHost());

        this.world.setSignal(at(-20, -17), 0);
        this.settle();
        this.checkLine(-20, 4, -17, 0);
    }

    @Test
    void aGridGoesOutWithItsSourceInOneStep() {
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                this.world.placeWire(at(x, z));
            }
        }
        this.world.setSignal(at(0, 0), 15);
        this.settle();
        assertEquals(3, this.world.power(at(6, 6)));

        long installed = this.turns.progress().installedFromTurns();
        this.world.setSignal(at(0, 0), 0);
        this.settle();
        assertEquals(0, this.world.power(at(1, 1)));
        assertEquals(1, this.turns.progress().installedFromTurns() - installed, "the grid kept itself powered");
    }

    @Test
    void theWeakerSourceTakesOver() {
        this.placeLine(0, 20, 0);
        this.world.setSignal(at(0, 0), 15);
        this.world.setSignal(at(3, 0), 9);
        this.settle();
        assertEquals(12, this.world.power(at(3, 0)));

        this.world.setSignal(at(0, 0), 0);
        this.settle();
        assertEquals(6, this.world.power(at(0, 0)));
        assertEquals(9, this.world.power(at(3, 0)));
        assertEquals(0, this.world.power(at(12, 0)));
    }

    @Test
    void aRemovedWireCutsTheLine() {
        this.placeLine(0, 10, 0);
        this.world.setSignal(at(0, 0), 15);
        this.settle();

        this.world.place(at(5, 0), Blocks.AIR.defaultBlockState());
        this.settle();
        assertEquals(11, this.world.power(at(4, 0)));
        assertEquals(0, this.world.power(at(6, 0)));
    }

    @Test
    void dustOnGlassOnlyTakesPower() {
        BlockPos low = at(0, 0);
        BlockPos high = low.east().above();
        this.world.placeWire(low);
        this.world.placeWire(high, Blocks.GLASS.defaultBlockState());
        this.world.setSignal(low, 15);
        this.settle();
        assertEquals(14, this.world.power(high));

        this.world.setSignal(low, 0);
        this.world.setSignal(high, 15);
        this.settle();
        assertEquals(0, this.world.power(low));

        this.world.place(high.below(), Blocks.STONE.defaultBlockState());
        this.settle();
        assertEquals(14, this.world.power(low));
    }

    /** The world's check uses vanilla's rule directly, and only one state fulfils it. */
    @Test
    void randomCircuitsSettleAsInVanilla() {
        for (int maxWires : new int[] {MAX_WIRES, 5}) {
            this.turns = this.connect(maxWires);
            Random random = new Random(maxWires);
            List<BlockPos> wires = this.placeRandomWires(random);
            for (int round = 0; round < 40; round++) {
                for (int i = 0; i < 4; i++) {
                    BlockPos pos = wires.get(random.nextInt(wires.size()));
                    switch (random.nextInt(4)) {
                        case 0 -> this.world.setSignal(pos, 15);
                        case 1 -> this.world.setSignal(pos, 0);
                        case 2 -> this.world.setSignal(pos, random.nextInt(16));
                        default -> this.world.place(pos.below(), random.nextBoolean()
                                ? Blocks.STONE.defaultBlockState() : Blocks.GLASS.defaultBlockState());
                    }
                    // Changes meet circuits that are on their way.
                    this.turns.pump();
                }
                this.settle();
            }
        }
    }

    private List<BlockPos> placeRandomWires(Random random) {
        List<BlockPos> wires = new ArrayList<>();
        BlockState[] grounds = {Blocks.STONE.defaultBlockState(), Blocks.GLASS.defaultBlockState()};
        for (int x = -12; x <= 12; x++) {
            for (int z = -12; z <= 12; z++) {
                if (random.nextInt(5) != 0) {
                    BlockPos pos = new BlockPos(x, Y + random.nextInt(3), z);
                    this.world.placeWire(pos, grounds[random.nextInt(grounds.length)]);
                    wires.add(pos);
                }
            }
        }
        return wires;
    }

    @Test
    void aSlowTurnOnlyHoldsUpItsOwnCircuit() {
        this.placeLine(-30, -20, 0);
        this.placeLine(20, 30, 0);
        this.holdWorkers(WORKERS - 1);

        this.world.setSignal(at(-30, 0), 15);
        this.world.setSignal(at(20, 0), 15);
        this.settle();
        this.checkLine(-30, -20, 0, 15);
        this.checkLine(20, 30, 0, 15);
    }

    @Test
    void aStaleSolutionIsNeverInstalled() {
        this.placeLine(0, 10, 0);
        this.holdWorkers(WORKERS);
        this.world.setSignal(at(0, 0), 15);
        this.turns.pump();
        assertTrue(this.pending(new ChunkPos(0, 0)).contains(at(0, 0)));

        // The same circuit still has its old turn, whose solution is out of date by now.
        this.world.setSignal(at(0, 0), 7);
        this.world.place(at(3, 0), Blocks.AIR.defaultBlockState());
        long solved = this.turns.progress().solvedByTurns();
        this.workersReleased.countDown();
        Threads.await(() -> this.turns.progress().solvedByTurns() > solved, "the turn was never done");
        this.turns.pump();
        assertEquals(0, this.world.power(at(0, 0)), "a stale solution was installed");
        assertEquals(1, this.turns.progress().refused());

        this.settle();
        this.checkLine(0, 2, 0, 7);
        assertEquals(0, this.world.power(at(4, 0)));
    }

    /** The wire has the right power again before its turn is done, so nothing is left to do for the second update. */
    @Test
    void aSolutionStaysStaleOnceItsWireHasBeenLookedAt() {
        this.placeLine(0, 10, 0);
        this.holdWorkers(WORKERS);
        this.world.setSignal(at(0, 0), 15);
        this.turns.pump();
        this.world.setSignal(at(0, 0), 0);
        this.turns.pump();

        long solved = this.turns.progress().solvedByTurns();
        this.workersReleased.countDown();
        Threads.await(() -> this.turns.progress().solvedByTurns() > solved, "the turn was never done");
        this.turns.pump();
        this.checkLine(0, 10, 0, 0);
        assertEquals(1, this.turns.progress().refused());
        this.settle();
    }

    /** Both are captured before either is installed, and the second one knows the shared wires only as they were. */
    @Test
    void circuitsThatShareWiresAreInstalledOneAfterTheOther() {
        this.placeLine(-20, 20, 0);
        this.holdWorkers(WORKERS);
        this.world.setSignal(at(-11, 0), 15);
        this.turns.pump();
        this.world.setSignal(at(11, 0), 15);
        this.turns.pump();
        long solved = this.turns.progress().solvedByTurns();
        this.workersReleased.countDown();
        Threads.await(() -> this.turns.progress().solvedByTurns() == solved + 2, "the turns were never done");

        this.turns.pump();
        assertEquals(1, this.turns.progress().refused());
        this.settle();
        assertEquals(4, this.world.power(at(0, 0)));
    }

    @Test
    void theHostSolvesWhatIsRefusedTooOften() {
        this.placeLine(0, 10, 0);
        for (int i = 0; i < RedstoneTurns.MAX_REFUSALS; i++) {
            long solved = this.turns.progress().solvedByTurns();
            this.world.setSignal(at(0, 0), 15 - i);
            this.turns.pump();
            Threads.await(() -> this.turns.progress().solvedByTurns() > solved, "the turn was never done");
        }
        this.world.setSignal(at(0, 0), 3);
        this.turns.pump();
        this.checkLine(0, 10, 0, 3);
        assertEquals(1, this.turns.progress().solvedByHost());
        assertEquals(RedstoneTurns.MAX_REFUSALS, this.turns.progress().refused());
    }

    @Test
    void manyUpdatesShareOneCircuit() {
        this.placeLine(0, 10, 0);
        long solved = this.turns.progress().solvedByTurns();
        for (int i = 0; i < 100; i++) {
            this.world.setSignal(at(i % 10, 0), i % 16);
        }
        this.settle();
        assertEquals(1, this.turns.progress().solvedByTurns() - solved);
    }

    @Test
    void whatIsOnItsWayIsSavedWithItsChunk() {
        this.placeLine(-20, -10, -1);
        this.holdWorkers(WORKERS);
        this.world.unsaved.clear();
        BlockPos source = at(-20, -1);
        this.world.setSignal(source, 15);
        assertTrue(this.world.unsaved.contains(ChunkPos.containing(source)));
        assertTrue(this.pending(ChunkPos.containing(source)).contains(source));

        this.turns.pump();
        assertTrue(this.pending(ChunkPos.containing(source)).contains(source));
        assertTrue(this.pending(new ChunkPos(0, 0)).isEmpty());
    }

    /** Nothing else may have changed in the chunk since it was saved, and its save must not keep the tick. */
    @Test
    void aChunkIsSavedAgainOnceItsUpdatesAreDone() {
        this.placeLine(-20, -10, -1);
        this.holdWorkers(WORKERS);
        BlockPos source = at(-20, -1);
        ChunkPos chunk = ChunkPos.containing(source);
        this.world.setSignal(source, 15);
        assertTrue(this.pending(chunk).contains(source));
        this.turns.pump();
        assertTrue(this.pending(chunk).contains(source), "a wire whose turn has not run is not saved");

        this.world.unsaved.clear();
        this.turns.pump();
        assertTrue(this.world.unsaved.isEmpty(), "a chunk with unfinished updates is saved again and again");
        this.world.setSignal(source, 0);
        this.workersReleased.countDown();
        this.settle();
        this.world.unsaved.clear();
        assertTrue(this.pending(chunk).isEmpty());

        this.world.setSignal(source, 0);
        assertTrue(this.pending(chunk).contains(source));
        this.world.unsaved.clear();
        this.settle();
        assertEquals(0, this.world.power(source));
        assertTrue(this.world.unsaved.contains(chunk), "the save keeps an update that is done");
    }

    /** As after a crash: the next session only knows what the chunk was saved with. */
    @Test
    void savedUpdatesGoOnAndOtherTicksStay() {
        this.placeLine(0, 10, 0);
        this.holdWorkers(WORKERS);
        BlockPos source = at(0, 0);
        this.world.setSignal(source, 15);
        List<SavedTick<Block>> saved = new ArrayList<>();
        SavedTick<Block> repeater = new SavedTick<>(Blocks.REPEATER, at(12, 0), 3, TickPriority.HIGH);
        saved.add(repeater);
        this.turns.packNoted(ChunkPos.containing(source), saved);
        assertTrue(saved.size() > 1, "no update was saved");

        this.turns = this.connect(MAX_WIRES);
        this.world.unsaved.clear();
        LevelChunkTicks<Block> resumed = this.turns.resume(new LevelChunkTicks<>(saved), 0);
        assertEquals(List.of(repeater), resumed.pack(0), "a saved tick of dust stays, or another one is lost");
        assertSame(resumed, this.turns.resume(resumed, 0));

        this.workersReleased.countDown();
        this.settle();
        this.checkLine(0, 10, 0, 15);
        assertTrue(this.world.unsaved.contains(ChunkPos.containing(source)));
    }

    /** The source is in one chunk, and the other one goes. Nothing may be installed there, and nothing is lost. */
    @Test
    void aSolutionWaitsForAChunkThatIsGone() {
        this.placeLine(-20, -10, 5);
        this.holdWorkers(WORKERS);
        BlockPos source = at(-20, 5);
        this.world.setSignal(source, 15);
        this.turns.pump();

        long solved = this.turns.progress().solvedByTurns();
        this.world.unloaded.add(ChunkPos.containing(at(-10, 5)));
        this.workersReleased.countDown();
        Threads.await(() -> this.turns.progress().solvedByTurns() > solved, "the turn was never done");
        this.pumpUntilRequest();
        assertEquals(1, this.turns.progress().refused());
        assertEquals(0, this.world.power(source));
        assertTrue(this.pending(ChunkPos.containing(source)).contains(source));

        for (int i = 0; i < 3; i++) {
            this.turns.pump();
        }
        assertEquals(List.of(ChunkPos.containing(source)), this.world.requested, "the same terrain is requested again");
        this.world.unloaded.clear();
        this.settle();
        this.checkLine(-20, -10, 5, 15);
    }

    @Test
    void aWireInAChunkThatIsNotThereWaits() {
        this.placeLine(4, 10, 4);
        this.world.setSignal(at(4, 4), 15);
        ChunkPos chunk = new ChunkPos(0, 0);
        this.world.unloaded.add(chunk);
        this.turns.pump();
        this.turns.pump();
        assertEquals(0, this.world.power(at(4, 4)));
        assertEquals(List.of(chunk), this.world.requested);
        assertTrue(this.pending(chunk).contains(at(4, 4)), "a wire that waits is not saved");

        // Another one around it is still missing, which a block that hears of a change could look into.
        this.world.unloaded.add(new ChunkPos(1, 1));
        this.world.unloaded.remove(chunk);
        this.turns.pump();
        assertEquals(0, this.world.power(at(4, 4)));
        assertFalse(this.turns.isIdle());

        this.world.unloaded.clear();
        this.settle();
        this.checkLine(4, 10, 4, 15);
        assertTrue(this.world.handedBack.isEmpty());
    }

    /** Only the last wire is in a chunk with a missing neighbour. */
    @Test
    void aLineGoesOnUntilMissingTerrainMatters() {
        this.placeLine(0, 31, 4);
        this.world.unloaded.add(new ChunkPos(2, 0));
        this.world.setSignal(at(2, 4), 15);
        this.pumpUntilRequest();
        this.checkLine(2, 15, 4, 15);
        assertEquals(0, this.world.power(at(16, 4)));
        assertEquals(List.of(new ChunkPos(1, 0)), this.world.requested);
        assertEquals(List.of(at(16, 4)), this.pending(new ChunkPos(1, 0)));
        assertEquals(1, this.turns.progress().waited());

        this.world.unloaded.clear();
        this.settle();
        this.checkLine(2, 31, 4, 15);
    }

    /** The wires at the edge can't be looked at and keep their power. Taken for a source, it would stay for good. */
    @Test
    void powerLeftAtTheEdgeKeepsNoLineOn() {
        this.placeLine(12, 31, 4);
        this.world.setSignal(at(18, 4), 15);
        this.settle();
        assertEquals(2, this.world.power(at(31, 4)));

        this.world.unloaded.add(new ChunkPos(2, 0));
        this.world.setSignal(at(18, 4), 0);
        this.pumpUntilRequest();
        this.checkLine(12, 15, 4, 0);
        assertEquals(13, this.world.power(at(16, 4)), "a wire changed although the edge can still reach it");
        assertEquals(15, this.world.power(at(18, 4)));

        this.world.unloaded.clear();
        this.settle();
        this.checkLine(12, 31, 4, 0);
    }

    private void pumpUntilRequest() {
        Threads.await(() -> {
            this.turns.pump();
            return !this.world.requested.isEmpty();
        }, "no terrain was requested");
    }

    /** The world fails as soon as a missing chunk is read, and its check finds every update that got lost. */
    @Test
    void randomCircuitsSettleWhileChunksComeAndGo() {
        Random random = new Random(7);
        List<BlockPos> wires = this.placeRandomWires(random);
        this.settle();
        for (int round = 0; round < 40; round++) {
            for (int i = 0; i < 8; i++) {
                ChunkPos chunk = new ChunkPos(random.nextInt(4) - 2, random.nextInt(4) - 2);
                if (!this.world.unloaded.remove(chunk)) {
                    this.world.unloaded.add(chunk);
                }
                this.world.setSignal(wires.get(random.nextInt(wires.size())), random.nextInt(16));
                this.turns.pump();
            }
            this.world.unloaded.clear();
            this.settle();
        }
        assertTrue(this.turns.progress().waited() > 0);
        assertTrue(this.world.handedBack.isEmpty());
    }

    /** Nothing may be saved with power that is out of date, so Minecraft loads the chunk in the end. */
    @Test
    void closingLeavesWhatStillWaitsToMinecraft() {
        this.placeLine(4, 10, 4);
        ChunkPos chunk = new ChunkPos(0, 0);
        this.world.unloaded.add(chunk);
        this.world.setSignal(at(4, 4), 15);
        this.turns.pump();
        assertTrue(this.pending(chunk).contains(at(4, 4)));
        this.world.unsaved.clear();

        this.turns.close();
        this.checkLine(4, 10, 4, 15);
        this.world.checkSettled();
        assertEquals(this.world.handedBack.size(), this.turns.progress().handedBack());
        assertTrue(this.turns.isIdle());
        assertTrue(this.pending(chunk).isEmpty());
        assertTrue(this.world.unsaved.contains(chunk));
    }

    @Test
    void closingFinishesEverythingWithoutAWorker() {
        this.placeLine(0, 10, 0);
        this.placeLine(0, 10, 8);
        this.holdWorkers(WORKERS);
        this.world.setSignal(at(0, 0), 15);
        this.turns.pump();
        this.world.setSignal(at(0, 8), 12);

        this.turns.close();
        this.turns.close();
        assertTrue(this.turns.isIdle());
        this.checkLine(0, 10, 0, 15);
        this.checkLine(0, 10, 8, 12);
        assertFalse(this.turns.defer(at(0, 0)), "dust has to be vanilla's after the end");
    }

    /** Those without a turn are neither lost nor left to the server thread, and a save has them. */
    @Test
    void moreCircuitsThanMayHaveATurnWaitForRoom() {
        int count = RedstoneTurns.MAX_SENT + 40;
        this.placeLoneWires(count);
        this.holdWorkers(WORKERS);
        for (int i = 0; i < count; i++) {
            this.world.setSignal(loneWire(i), 15);
        }

        int full = RedstoneTurns.MAX_SENT + WORKERS;
        Threads.await(() -> {
            this.turns.pump();
            return this.pool.ownerCount() == full;
        }, "the circuits got no turns");
        for (int i = 0; i < 3; i++) {
            this.turns.pump();
        }
        assertEquals(full, this.pool.ownerCount(), "more circuits than allowed have a turn");
        for (int i = 0; i < count; i++) {
            assertEquals(List.of(loneWire(i)), this.pending(ChunkPos.containing(loneWire(i))));
        }

        this.workersReleased.countDown();
        this.settle();
        for (int i = 0; i < count; i++) {
            assertEquals(15, this.world.power(loneWire(i)));
        }
        assertEquals(0, this.turns.progress().solvedByHost());
    }

    /** More than may have a turn at a time, and no worker is there to run one. */
    @Test
    void closingFinishesManyUnrelatedUpdates() {
        int count = RedstoneTurns.MAX_SENT + 40;
        this.placeLoneWires(count);
        this.holdWorkers(WORKERS);
        for (int i = 0; i < count; i++) {
            this.world.setSignal(loneWire(i), 15);
        }
        this.turns.pump();

        this.turns.close();
        assertTrue(this.turns.isIdle());
        this.world.checkSettled();
        assertEquals(count, this.turns.progress().solvedByHost());
        assertTrue(this.world.handedBack.isEmpty());
    }

    /** All chunks but the last one stay without their terrain. */
    @Test
    void manyChunksThatWaitDoNotHoldUpOneWhoseTerrainCame() {
        int count = 3 * RedstoneTurns.MAX_TERRAIN_CHECKS;
        this.placeLoneWires(count);
        for (int i = 0; i < count; i++) {
            this.world.unloaded.add(ChunkPos.containing(loneWire(i)));
            this.world.setSignal(loneWire(i), 15);
        }
        Threads.await(() -> {
            this.turns.pump();
            return this.world.requested.size() == count;
        }, "not every chunk was requested");

        BlockPos last = loneWire(count - 1);
        this.world.unloaded.remove(ChunkPos.containing(last));
        Threads.await(() -> {
            this.turns.pump();
            return this.world.power(last) == 15;
        }, "chunks without terrain hold up the others");
        assertEquals(count - 1, this.world.unloaded.size());

        this.world.unloaded.clear();
        this.settle();
    }

    /** Minecraft lets requested terrain go after a while, also if some of it was never loaded. */
    @Test
    void terrainThatDoesNotComeIsRequestedAgain() {
        this.placeLoneWires(1);
        ChunkPos chunk = ChunkPos.containing(loneWire(0));
        this.world.unloaded.add(chunk);
        this.world.setSignal(loneWire(0), 15);
        for (int i = 0; i < RedstoneTurns.REQUEST_PUMPS; i++) {
            this.turns.pump();
        }
        assertEquals(List.of(chunk), this.world.requested);
        this.turns.pump();
        assertEquals(List.of(chunk, chunk), this.world.requested);

        this.world.unloaded.clear();
        this.settle();
        assertEquals(15, this.world.power(loneWire(0)));
    }

    /** The wire is a seed of one circuit and noted for the next, and a save has one tick for it. */
    @Test
    void aWireThatIsUnfinishedTwiceIsSavedOnce() {
        this.placeLoneWires(1);
        BlockPos wire = loneWire(0);
        this.holdWorkers(WORKERS);
        this.world.setSignal(wire, 15);
        this.turns.pump();
        this.world.setSignal(wire, 7);
        assertEquals(List.of(wire), this.pending(ChunkPos.containing(wire)));
        this.turns.pump();
        assertEquals(List.of(wire), this.pending(ChunkPos.containing(wire)));

        this.workersReleased.countDown();
        this.settle();
        assertEquals(7, this.world.power(wire));
        assertTrue(this.pending(ChunkPos.containing(wire)).isEmpty());
    }

    @Test
    void theHostSolvesWhatAFullPoolDoesNotTake() {
        this.placeLoneWires(1);
        this.holdWorkers(WORKERS);
        while (this.pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> { }) != null) {
            // Each of them takes a place and keeps it.
        }

        this.world.setSignal(loneWire(0), 15);
        this.turns.pump();
        assertEquals(15, this.world.power(loneWire(0)));
        assertEquals(1, this.turns.progress().solvedByHost());
        assertTrue(this.turns.isIdle());
    }

    @Test
    void anIdleLevelKeepsNoTurns() {
        this.placeLoneWires(50);
        for (int i = 0; i < 50; i++) {
            this.world.setSignal(loneWire(i), 15);
        }
        this.settle();
        Threads.await(() -> this.pool.ownerCount() == 0, "a circuit that is done keeps its place in the pool");
    }

    /** Each is in a chunk of its own, and has another one between it and the next. */
    private static BlockPos loneWire(int index) {
        return at(8 + 32 * index, 8);
    }

    private void placeLoneWires(int count) {
        for (int i = 0; i < count; i++) {
            this.world.placeWire(loneWire(i));
        }
        this.settle();
    }
}
