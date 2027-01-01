package com.synsenetwork.vanadium.due;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The queues without vanilla's containers, whose part {@link #schedule} plays. That the mixins connect the two is for
 * the live suite.
 */
@Timeout(60)
final class DueQueuesTest {
    private static final int WORKERS = 2;
    private static final int NO_LIMIT = 65_536;

    /** Enough for a turn. */
    private static final int MANY = 4 * DueQueues.MAX_UNAIDED;

    /** A game time that no test reaches tick by tick. */
    private static final long FAR = 1L << 40;

    private static final String REPEATER = "repeater";
    private static final String WATER = "water";

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 1024, 1,
            (_, thrown) -> this.failure.compareAndSet(null, thrown));
    private final CountDownLatch workersReleased = new CountDownLatch(1);

    private final Queue<ScheduledTick<String>> admitted = new ArrayDeque<>();
    private final Set<Long> halted = new HashSet<>();
    private final DueQueues<String> queues =
            new DueQueues<>(this.pool, key -> !this.halted.contains(key), this.admitted);

    private final Map<Long, DueColumn<String>> columns = new HashMap<>();
    private final Map<Long, Set<ScheduledTick<?>>> positions = new HashMap<>();
    private long nextOrder;

    @AfterEach
    void endTurns() {
        this.workersReleased.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    /** Keeps every worker inside a turn until {@link #workersReleased} opens. */
    private void holdWorkers() {
        CountDownLatch held = new CountDownLatch(WORKERS);
        for (int i = 0; i < WORKERS; i++) {
            TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, i, (_, _) -> {
                held.countDown();
                Threads.await(this.workersReleased);
            });
            assertNotNull(handle);
            handle.signal();
        }
        Threads.await(held);
    }

    private DueColumn<String> column(BlockPos pos) {
        return this.columns.computeIfAbsent(ChunkPos.pack(pos), key -> this.queues.column(key, this.positions(key)));
    }

    private Set<ScheduledTick<?>> positions(long key) {
        return this.positions.computeIfAbsent(key,
                _ -> new ObjectOpenCustomHashSet<>(ScheduledTick.UNIQUE_TICK_HASH));
    }

    /** As vanilla's container does it, which keeps the first of two equal ticks. */
    private void schedule(ScheduledTick<String> tick) {
        if (this.positions(ChunkPos.pack(tick.pos())).add(tick)) {
            this.column(tick.pos()).add(tick);
        }
    }

    private void schedule(String type, BlockPos pos, long time, TickPriority priority) {
        this.schedule(new ScheduledTick<>(type, pos, time, priority, this.nextOrder++));
    }

    private void schedule(String type, BlockPos pos, long time) {
        this.schedule(type, pos, time, TickPriority.NORMAL);
    }

    /** As {@link DueTicks} does it. What is scheduled there afterwards is in a column of its own. */
    private void unload(BlockPos pos) {
        long key = ChunkPos.pack(pos);
        this.positions.remove(key);
        this.columns.remove(key).clear();
    }

    /** Ticks of which each is due later than all that came after it. */
    private void scheduleManyBackwards(int chunkX, long firstTime) {
        for (int i = 0; i < MANY; i++) {
            this.schedule(WATER, new BlockPos(chunkX * 16, i, 0), firstTime + MANY - 1 - i);
        }
    }

    private List<ScheduledTick<String>> collect(long time, int limit) {
        this.queues.collect(time, limit);
        List<ScheduledTick<String>> ticks = new ArrayList<>(this.admitted);
        this.admitted.clear();
        return ticks;
    }

    private List<BlockPos> collectPositions(long time, int limit) {
        return this.collect(time, limit).stream().map(ScheduledTick::pos).toList();
    }

    @Test
    void ticksRunByPriorityAndThenInTheOrderOfTheirArrivalAcrossColumns() {
        BlockPos west = new BlockPos(-1, 0, -1);
        BlockPos east = new BlockPos(0, 0, 0);
        this.schedule(REPEATER, west, 2);
        this.schedule(REPEATER, east, 2);
        this.schedule(REPEATER, west.above(), 2);
        this.schedule(REPEATER, east.above(), 2, TickPriority.EXTREMELY_HIGH);
        this.schedule(REPEATER, west.above(2), 2, TickPriority.LOW);

        assertEquals(List.of(), this.collectPositions(1, NO_LIMIT));
        assertEquals(List.of(east.above(), west, east, west.above(), west.above(2)),
                this.collectPositions(2, NO_LIMIT));
        assertEquals(List.of(), this.collectPositions(3, NO_LIMIT));
    }

    @Test
    void aTurnPutsManyTicksInOrderBeforeTheyAreDue() {
        this.scheduleManyBackwards(-3, 10);
        this.queues.seal();
        Threads.await(() -> this.queues.progress().orderedByTurns() == MANY, "no turn put the ticks in order");

        for (int i = 0; i < MANY; i++) {
            assertEquals(List.of(new BlockPos(-48, MANY - 1 - i, 0)), this.collectPositions(10 + i, NO_LIMIT));
        }
        assertEquals(new DueProgress(MANY, 0, MANY, MANY), this.queues.progress());
        assertTrue(this.column(new BlockPos(-48, 0, 0)).isEmpty());
    }

    /** The server thread must neither wait for a worker nor run a tick late, and the late turn must change nothing. */
    @Test
    void ticksRunOnTimeWhileNoWorkerGetsToThem() {
        this.holdWorkers();
        this.scheduleManyBackwards(0, 10);
        this.queues.seal();

        int half = MANY / 2;
        for (int i = 0; i < half; i++) {
            assertEquals(List.of(new BlockPos(0, MANY - 1 - i, 0)), this.collectPositions(10 + i, NO_LIMIT));
        }

        // A second run, which comes before the first turn.
        this.scheduleManyBackwards(1, 1_000);
        this.queues.seal();
        this.workersReleased.countDown();
        Threads.await(() -> this.queues.progress().orderedByTurns() == MANY, "no turn came after the workers' release");
        for (int i = half; i < MANY; i++) {
            assertEquals(List.of(new BlockPos(0, MANY - 1 - i, 0)), this.collectPositions(10 + i, NO_LIMIT));
        }
        assertEquals(new DueProgress(MANY, MANY, MANY, 0), this.queues.progress());
    }

    @Test
    void fewTicksWakeNoWorker() {
        for (int i = 0; i < DueQueues.MAX_UNAIDED; i++) {
            this.schedule(REPEATER, new BlockPos(0, i, 0), 1);
        }
        assertEquals(DueQueues.MAX_UNAIDED, this.collect(1, NO_LIMIT).size());
        assertEquals(new DueProgress(0, 0, DueQueues.MAX_UNAIDED, 0), this.queues.progress());
    }

    @Test
    void whatIsOverTheLimitRunsNextAndBeforeYoungerTicks() {
        BlockPos old = new BlockPos(0, 0, 0);
        BlockPos urgent = new BlockPos(16, 0, 0);
        for (int i = 0; i < 3; i++) {
            this.schedule(WATER, old.above(i), 1);
        }
        assertEquals(List.of(old, old.above()), this.collectPositions(1, 2));
        assertEquals(1, this.column(old).size());

        this.schedule(WATER, urgent, 2, TickPriority.EXTREMELY_HIGH);
        assertEquals(List.of(old.above(2)), this.collectPositions(2, 1));
        assertEquals(List.of(urgent), this.collectPositions(3, 1));
    }

    @Test
    void aColumnThatDoesNotTickKeepsItsTicksAndHoldsUpNoOther() {
        BlockPos halted = new BlockPos(-17, 0, 5);
        BlockPos ticking = new BlockPos(-16, 0, 5);
        this.halted.add(ChunkPos.pack(halted));
        this.schedule(REPEATER, halted, 1);
        this.schedule(REPEATER, ticking, 1);

        assertEquals(List.of(ticking), this.collectPositions(1, NO_LIMIT));
        assertEquals(List.of(), this.collectPositions(2, NO_LIMIT));
        assertEquals(1, this.column(halted).size());

        this.halted.clear();
        assertEquals(List.of(halted), this.collectPositions(3, NO_LIMIT));
    }

    /** An observer asks whether it is scheduled, and schedules itself again from its own callback. */
    @Test
    void anAdmittedTickCanBeScheduledAgain() {
        BlockPos pos = new BlockPos(3, 0, 3);
        this.schedule(REPEATER, pos, 1);
        this.schedule(REPEATER, pos, 5);
        assertEquals(1, this.column(pos).size());

        assertEquals(1, this.collect(1, NO_LIMIT).size());
        assertFalse(this.positions(ChunkPos.pack(pos)).contains(ScheduledTick.probe(REPEATER, pos)));
        this.schedule(REPEATER, pos, 1);
        assertEquals(List.of(pos), this.collectPositions(2, NO_LIMIT));
        assertEquals(List.of(), this.collectPositions(5, NO_LIMIT));
    }

    @Test
    void removedTicksNeverRunAlsoIfATurnHasThem() {
        this.holdWorkers();
        this.scheduleManyBackwards(0, 10);
        this.queues.seal();
        DueColumn<String> column = this.column(BlockPos.ZERO);
        column.removeScheduled(tick -> tick.pos().getY() % 2 == 0);
        assertEquals(MANY / 2, column.size());

        // The position is free again.
        BlockPos again = new BlockPos(0, 2, 0);
        this.schedule(WATER, again, 1);
        this.workersReleased.countDown();
        assertEquals(List.of(again), this.collectPositions(1, NO_LIMIT));
        List<BlockPos> rest = this.collectPositions(10 + MANY, NO_LIMIT);
        assertEquals(MANY / 2, rest.size());
        assertTrue(rest.stream().allMatch(pos -> pos.getY() % 2 == 1));
        assertTrue(column.isEmpty());
    }

    @Test
    void nothingRunsOfAColumnThatIsCleared() {
        this.scheduleManyBackwards(0, 10);
        this.scheduleManyBackwards(1, 10);
        this.queues.seal();
        this.schedule(REPEATER, BlockPos.ZERO, 10);
        this.column(BlockPos.ZERO).clear();

        List<BlockPos> ran = this.collectPositions(10 + MANY, NO_LIMIT);
        assertEquals(MANY, ran.size());
        assertTrue(ran.stream().allMatch(pos -> pos.getX() == 16));
    }

    /** A chunk may come and go for hours before its ticks would have been due, also while nothing is collected. */
    @Test
    void columnsThatGoAreReleasedLongBeforeTheirTicksAreDue() {
        BlockPos staying = new BlockPos(-16, 0, 0);
        this.schedule(REPEATER, staying, FAR);
        this.queues.seal();
        assertEquals(1, this.queues.heldCount());

        for (int i = 0; i < 1_000; i++) {
            this.schedule(WATER, BlockPos.ZERO, FAR + i);
            this.queues.seal();
            this.schedule(WATER, BlockPos.ZERO.above(), Long.MAX_VALUE);
            this.queues.seal();
            this.schedule(WATER, BlockPos.ZERO.above(2), FAR);
            assertEquals(4, this.queues.heldCount());

            this.unload(BlockPos.ZERO);
            assertEquals(1, this.queues.heldCount());
        }
        assertEquals(List.of(staying), this.collectPositions(FAR, NO_LIMIT));
        assertEquals(0, this.queues.heldCount());
    }

    /** Runs wait for a later tick than at first once some of theirs were admitted, and must still be found. */
    @Test
    void columnsAreReleasedInEveryStateOfTheirRuns() {
        BlockPos begun = new BlockPos(0, 0, 0);
        BlockPos overLimit = new BlockPos(16, 0, 0);
        BlockPos halted = new BlockPos(32, 0, 0);
        this.schedule(REPEATER, begun, 1);
        this.schedule(REPEATER, begun.above(), FAR);
        assertEquals(List.of(begun), this.collectPositions(1, NO_LIMIT));

        this.halted.add(ChunkPos.pack(halted));
        this.schedule(REPEATER, overLimit, 2);
        this.schedule(REPEATER, overLimit.above(), 2);
        this.schedule(REPEATER, halted, 2);
        assertEquals(List.of(overLimit), this.collectPositions(2, 1));
        assertEquals(3, this.queues.heldCount());

        // No tick comes in between, as in a frozen game.
        this.unload(halted);
        assertEquals(2, this.queues.heldCount());
        this.unload(overLimit);
        assertEquals(1, this.queues.heldCount());
        this.unload(begun);
        assertEquals(0, this.queues.heldCount());
        this.halted.clear();
        assertEquals(List.of(), this.collectPositions(FAR, NO_LIMIT));
    }

    /** Each removal begins the column again. That must not add up, and the earliest tick left decides. */
    @Test
    void aColumnWhoseTicksAreReplacedWaitsForTheEarliestLeft() {
        this.schedule(REPEATER, BlockPos.ZERO, 5);
        for (int i = 0; i < 1_000; i++) {
            if (i % 2 == 0) {
                this.queues.seal();
            }
            BlockPos replaced = new BlockPos(1, 0, 0);
            this.schedule(WATER, replaced, 1);
            this.column(replaced).removeScheduled(tick -> tick.type().equals(WATER));
            assertEquals(1, this.queues.heldCount());
        }

        assertEquals(List.of(), this.collectPositions(4, NO_LIMIT));
        assertEquals(List.of(BlockPos.ZERO), this.collectPositions(5, NO_LIMIT));
        assertEquals(0, this.queues.heldCount());
    }

    /** A chunk is loaded again at the same place while a worker has yet to get to the ticks of the one before. */
    @Test
    void aReplacedColumnLeavesNothingToItsSuccessor() {
        this.holdWorkers();
        this.scheduleManyBackwards(0, 10);
        this.queues.seal();
        this.unload(BlockPos.ZERO);
        this.schedule(REPEATER, BlockPos.ZERO, 12);
        assertEquals(1, this.queues.heldCount());

        this.workersReleased.countDown();
        assertEquals(List.of(), this.collectPositions(11, NO_LIMIT));
        assertEquals(List.of(BlockPos.ZERO), this.collectPositions(10 + MANY, NO_LIMIT));
        assertEquals(0, this.queues.heldCount());
    }

    /** For saves: queued ticks are in the column's iteration, and admitted ones in front of what vanilla packs. */
    @Test
    void aColumnHasEveryTickThatHasNotRun() {
        for (int i = 0; i < MANY; i++) {
            this.schedule(WATER, new BlockPos(-1, i, 0), 1 + i % 4);
        }
        this.schedule(WATER, new BlockPos(0, 0, 0), 1);
        this.queues.collect(2, NO_LIMIT);
        this.schedule(WATER, new BlockPos(-1, MANY, 0), 9);
        DueColumn<String> column = this.column(new BlockPos(-1, 0, 0));

        Set<BlockPos> found = new HashSet<>();
        for (ScheduledTick<String> tick : column) {
            assertTrue(tick.triggerTick() > 2);
            assertTrue(found.add(tick.pos()));
        }
        assertEquals(column.size(), found.size());

        List<SavedTick<String>> packed = new ArrayList<>();
        column.packAdmitted(packed, 2);
        for (int i = 0; i < packed.size(); i++) {
            assertEquals(i < packed.size() / 2 ? -1 : 0, packed.get(i).delay());
            assertTrue(found.add(packed.get(i).pos()));
        }
        assertEquals(MANY + 1, found.size());
    }

    @Test
    void pollGivesTheFirstTickOfAllRuns() {
        this.schedule(REPEATER, new BlockPos(0, 0, 0), 7);
        this.queues.seal();
        this.schedule(REPEATER, new BlockPos(0, 1, 0), 3);
        this.queues.seal();
        this.schedule(REPEATER, new BlockPos(0, 2, 0), 5);

        DueColumn<String> column = this.column(BlockPos.ZERO);
        for (long time : new long[] {3, 5, 7}) {
            ScheduledTick<String> tick = column.poll();
            assertNotNull(tick);
            assertEquals(time, tick.triggerTick());
        }
        assertNull(column.poll());
        assertEquals(List.of(), this.collectPositions(10, NO_LIMIT));
    }

    /** In columns around 0, 0, against Minecraft's own queues. */
    @Test
    void aRandomScheduleRunsAsInVanilla() {
        LevelTicks<String> vanilla = new LevelTicks<>(_ -> true);
        for (int x = -2; x <= 1; x++) {
            for (int z = -2; z <= 1; z++) {
                vanilla.addContainer(new ChunkPos(x, z), new LevelChunkTicks<>());
            }
        }

        Random random = new Random(263);
        for (int time = 1; time <= 200; time++) {
            int now = time;
            int arrivals = random.nextInt(60);
            for (int i = 0; i < arrivals; i++) {
                ScheduledTick<String> tick = this.randomTick(random, now);
                vanilla.schedule(tick);
                this.schedule(tick);
            }

            List<BlockPos> vanillaPositions = new ArrayList<>();
            vanilla.tick(now, NO_LIMIT, (pos, _) -> vanillaPositions.add(pos));
            assertEquals(vanillaPositions, this.collectPositions(now, NO_LIMIT), () -> "in tick " + now);
            if (time % 2 == 0) {
                this.queues.seal();
            }
        }
        assertEquals(vanilla.count(), this.columns.values().stream().mapToInt(DueColumn::size).sum());
    }

    private ScheduledTick<String> randomTick(Random random, int now) {
        BlockPos pos = new BlockPos(random.nextInt(-32, 32), random.nextInt(2), random.nextInt(-32, 32));
        TickPriority[] priorities = TickPriority.values();
        return new ScheduledTick<>(random.nextBoolean() ? REPEATER : WATER, pos, now + random.nextInt(6),
                priorities[random.nextInt(priorities.length)], this.nextOrder++);
    }
}
