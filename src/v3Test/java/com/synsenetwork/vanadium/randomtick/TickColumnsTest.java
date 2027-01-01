package com.synsenetwork.vanadium.randomtick;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The test's thread is the host, and the clock of its time limits only moves when a block takes time. All blocks have
 * random ticks, so a chunk ticks as many in each game tick as the game rule says.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class TickColumnsTest {
    private static final int WORKERS = 2;
    private static final int SPEED = 3;

    /** The chunk that a test holds, and another one. */
    private static final String HELD = "held";
    private static final int HELD_X = -1;
    private static final String OTHER = "other";
    private static final int OTHER_X = 1;
    private static final int Z = -7;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 2 * TickColumns.MAX_DRAWS, 1,
            (_, thrown) -> this.failure.set(thrown));
    private final TickWorld world = new TickWorld();
    private final TickColumns<String> columns =
            new TickColumns<>(this.world, TickWorld.BLOCKS, this.pool, () -> this.world.nanos);

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.columns.close();
        this.pool.close();
        assertNull(this.failure.get(), "a turn failed");
    }

    private void holdDraws() {
        this.columns.setGate((chunkX, _) -> {
            if (chunkX == HELD_X) {
                this.held.countDown();
                Threads.await(this.release);
            }
        });
    }

    /** One game tick in which these chunks tick. */
    private void tick(int speed, String... chunks) {
        this.columns.beginTick(speed);
        for (String chunk : chunks) {
            this.columns.visit(chunk, chunk.startsWith(HELD) ? HELD_X : OTHER_X, Z);
        }
        this.columns.endTick();
    }

    private static List<String> manyChunks(int count) {
        List<String> chunks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            chunks.add("chunk " + i);
        }
        return chunks;
    }

    /** One game tick in which the chunks with these indices tick. The first of the list is where a test holds one. */
    private void tickMany(List<String> chunks, int from, int to) {
        this.columns.beginTick(SPEED);
        for (int i = from; i < to; i++) {
            this.columns.visit(chunks.get(i), HELD_X - i, Z);
        }
        this.columns.endTick();
    }

    /** Waits until no more than so many draws are left in the pool. The next game tick finds the answers. */
    private void awaitDraws(int left) {
        Threads.await(() -> this.failure.get() != null || this.pool.ownerCount() <= left, "the draws don't end");
        assertNull(this.failure.get(), "a turn failed");
    }

    @Test
    void chunksGetWhatTheGameRuleSays() {
        int ticks = 3 * TickDraw.MAX_TICKS;
        for (int i = 0; i < ticks; i++) {
            this.tick(SPEED, HELD, OTHER);
            this.awaitDraws(0);
        }
        // The first game tick only asks for the draw, and the second one catches up.
        assertEquals(ticks * SPEED, this.world.ticked(HELD));
        assertEquals(ticks * SPEED, this.world.ticked(OTHER));
        assertEquals(0, this.columns.progress().missed());
        assertEquals(1, this.world.copies.get(OTHER), "a section was copied again without an edit");
    }

    @Test
    void aHeldChunkDelaysNoOther() {
        this.holdDraws();
        this.tick(SPEED, HELD, OTHER);
        Threads.await(this.held);

        int ticks = 2 * TickDraw.MAX_TICKS;
        for (int i = 1; i < ticks; i++) {
            this.awaitDraws(1);
            this.tick(SPEED, HELD, OTHER);
        }
        assertEquals(ticks * SPEED, this.world.ticked(OTHER));
        assertEquals(0, this.world.ticked(HELD));
        assertEquals(ticks - TickColumns.MAX_OWED, this.columns.progress().missed());

        this.release.countDown();
        this.awaitDraws(0);
        this.tick(SPEED, HELD);
        assertEquals(TickColumns.MAX_OWED * SPEED, this.world.ticked(HELD), "the held chunk caught up on more");
    }

    @Test
    void slowBlocksAreBoundedAndTakeTurns() {
        int speed = 200;
        this.tick(speed, HELD, OTHER);
        this.awaitDraws(0);

        this.world.nanosPerBlock = TimeUnit.MILLISECONDS.toNanos(1);
        int blocksPerTick = (int) (TickColumns.RUN_NANOS / this.world.nanosPerBlock);
        for (int i = 0; i < 50; i++) {
            long before = this.columns.progress().ticked();
            this.tick(speed, HELD, OTHER);
            this.awaitDraws(0);
            assertEquals(blocksPerTick, this.columns.progress().ticked() - before);
        }
        // Precipitation counts as a block for the limit, but not here.
        assertEquals(this.world.ticked(HELD), this.world.ticked(OTHER), 2 * TickColumns.SLICE);
        assertTrue(this.world.ticked(HELD) > TickColumns.SLICE);
        assertEquals(2, this.columns.progress().columns());
        assertTrue(this.columns.progress().missed() > 0, "the ticks that nobody gets to pile up");
    }

    @Test
    void theHighestSpeedStaysBounded() {
        for (int i = 0; i < 10; i++) {
            long before = this.columns.progress().ticked();
            this.tick(Integer.MAX_VALUE, OTHER);
            this.awaitDraws(0);
            long ticked = this.columns.progress().ticked() - before;
            assertTrue(ticked <= 2 * TickDraw.HITS, () -> "one game tick had " + ticked + " random ticks");
        }
        assertTrue(this.world.ticked(OTHER) > 0);
    }

    @Test
    void aChangedGameRuleDropsWhatWasDrawn() {
        this.tick(SPEED, OTHER);
        this.awaitDraws(0);
        this.tick(SPEED, OTHER);
        int before = this.world.ticked(OTHER);
        assertEquals(2 * SPEED, before);

        this.tick(0, OTHER);
        assertEquals(before, this.world.ticked(OTHER));
        assertEquals(0, this.columns.progress().columns());

        this.tick(1, OTHER);
        this.awaitDraws(0);
        this.tick(1, OTHER);
        assertEquals(before + 2, this.world.ticked(OTHER));

        // Without a stop in between, what is left of the other speed doesn't count either.
        this.tick(SPEED, OTHER);
        assertEquals(before + 2, this.world.ticked(OTHER));
        this.awaitDraws(0);
        this.tick(SPEED, OTHER);
        assertEquals(before + 2 + 2 * SPEED, this.world.ticked(OTHER));
    }

    @Test
    void aDrawForAnOldGameRuleIsThrownAway() {
        this.holdDraws();
        this.tick(SPEED, HELD);
        Threads.await(this.held);
        this.tick(1, HELD);
        this.release.countDown();
        this.awaitDraws(0);

        this.tick(1, HELD);
        assertEquals(0, this.world.ticked(HELD), "ticks of the old game rule were run");
        this.awaitDraws(0);
        this.tick(1, HELD);
        assertEquals(3, this.world.ticked(HELD));
    }

    @Test
    void aChunkThatComesBackHasNothingOfTheOldOne() {
        this.holdDraws();
        this.tick(SPEED, HELD);
        Threads.await(this.held);

        this.columns.unload(HELD, HELD_X, Z);
        assertFalse(this.columns.contains(ChunkPos.pack(HELD_X, Z)));
        assertEquals(0, this.columns.progress().draws());

        // Another chunk at the same place. The late unload of the old one must not touch it.
        String again = HELD + " again";
        this.tick(SPEED, again);
        this.columns.unload(HELD, HELD_X, Z);
        assertTrue(this.columns.contains(ChunkPos.pack(HELD_X, Z)));

        this.release.countDown();
        this.awaitDraws(0);
        this.tick(SPEED, again);
        assertEquals(0, this.world.ticked(HELD), "a chunk that is gone was ticked");
        assertEquals(2 * SPEED, this.world.ticked(again));
        assertEquals(1, this.world.copies.get(again));
    }

    @Test
    void aBlockCanLetItsOwnChunkGo() {
        this.tick(SPEED, OTHER);
        this.awaitDraws(0);
        this.world.onTick = chunk -> {
            this.world.stopped.add(chunk);
            this.columns.unload(chunk, OTHER_X, Z);
        };
        this.tick(SPEED, OTHER);
        assertEquals(1, this.world.ticked(OTHER));
        assertEquals(0, this.columns.progress().columns());
        assertEquals(0, this.columns.progress().late());
    }

    @Test
    void aChunkThatStopsTickingIsForgotten() {
        this.tick(SPEED, OTHER);
        this.awaitDraws(0);

        // The level went through its chunks before a block made this one stop.
        this.world.stopped.add(OTHER);
        this.tick(SPEED, OTHER);
        assertEquals(0, this.world.ticked(OTHER));

        for (int i = 0; i < 2 * TickColumns.MAX_IDLE_TICKS; i++) {
            this.tick(SPEED);
        }
        assertEquals(0, this.columns.progress().columns());
        assertEquals(0, this.world.ticked(OTHER));
    }

    /** A block that ticks can change its section, as crops do. */
    @Test
    void anEditedSectionIsCopiedAgainForTheNextDraw() {
        this.world.onTick = chunk -> this.world.edits.merge(chunk, 1, Integer::sum);
        int ticks = 2 * TickDraw.MAX_TICKS;
        for (int i = 0; i < ticks; i++) {
            this.tick(SPEED, OTHER);
            this.awaitDraws(0);
        }
        assertEquals(ticks * SPEED, this.world.ticked(OTHER));
        int copies = this.world.copies.get(OTHER);
        assertTrue(copies >= 2 && copies <= 3, () -> "the section was copied " + copies + " times");
    }

    @Test
    void aFullPoolOnlyDelays() {
        List<TurnHandle> others = this.fillPool();
        this.tick(SPEED, OTHER);
        this.tick(SPEED, OTHER);
        assertEquals(0, this.columns.progress().draws());

        others.forEach(TurnHandle::retire);
        this.tick(SPEED, OTHER);
        assertEquals(1, this.columns.progress().draws());
        this.awaitDraws(0);
        this.tick(SPEED, OTHER);
        assertEquals(4 * SPEED, this.world.ticked(OTHER));
    }

    @Test
    void chunksThatStopTickingDontWaitForAFullPool() {
        List<TurnHandle> others = this.fillPool();
        this.tick(SPEED, HELD);
        others.forEach(TurnHandle::retire);

        this.tick(SPEED, OTHER);
        assertEquals(1, this.columns.progress().draws(), "a chunk that doesn't tick got a draw");

        // It asks again when it ticks again.
        this.tick(SPEED, HELD);
        this.awaitDraws(0);
        this.tick(SPEED, HELD);
        assertEquals(3 * SPEED, this.world.ticked(HELD));
    }

    /** As after a teleport: the chunks stay loaded, but don't tick, and their answers are never asked for. */
    @Test
    void manyChunksThatStopTickingMakeRoomForAnother() {
        int count = TickColumns.MAX_DRAWS + 10;
        List<String> chunks = manyChunks(count);
        this.tickMany(chunks, 0, count);
        assertEquals(TickColumns.MAX_DRAWS, this.columns.progress().draws());
        this.awaitDraws(0);

        this.tick(SPEED, OTHER);
        this.awaitDraws(0);
        this.tick(SPEED, OTHER);
        assertEquals(2 * SPEED, this.world.ticked(OTHER));
        assertEquals(count + 1, this.columns.progress().columns(), "the room came from forgetting idle chunks");
        assertFalse(this.world.copies.containsKey(chunks.getLast()), "a chunk that doesn't tick got a draw");

        // One whose answer was taken goes on with it, and one that no longer waited asks again.
        this.tickMany(chunks, 0, count);
        assertEquals(2 * SPEED, this.world.ticked(chunks.getFirst()));
        this.awaitDraws(0);
        this.tickMany(chunks, 0, count);
        assertEquals(3 * SPEED, this.world.ticked(chunks.getLast()));
    }

    @Test
    void aHeldDrawDoesNotHideTheFinishedOnes() {
        this.holdDraws();
        this.tickMany(manyChunks(TickColumns.MAX_DRAWS), 0, TickColumns.MAX_DRAWS);
        Threads.await(this.held);
        this.awaitDraws(1);

        this.tick(SPEED, OTHER);
        this.awaitDraws(1);
        this.tick(SPEED, OTHER);
        assertEquals(2 * SPEED, this.world.ticked(OTHER));
    }

    @Test
    void makingRoomIsBoundedInEachGameTick() {
        int count = TickColumns.MAX_DRAWS + TickColumns.MAX_DRAW_CHECKS + 1;
        List<String> chunks = manyChunks(count);
        this.tickMany(chunks, 0, TickColumns.MAX_DRAWS);
        this.awaitDraws(0);

        this.tickMany(chunks, TickColumns.MAX_DRAWS, count);
        assertEquals(TickColumns.MAX_DRAWS, this.columns.progress().draws());
        assertEquals(count - 1, this.world.copies.size(), "more or fewer chunks got room than were looked at");
        this.awaitDraws(0);
        this.tickMany(chunks, TickColumns.MAX_DRAWS, count);
        assertEquals(count, this.world.copies.size());
    }

    private List<TurnHandle> fillPool() {
        List<TurnHandle> others = new ArrayList<>();
        for (TurnHandle handle = this.admit(); handle != null; handle = this.admit()) {
            others.add(handle);
        }
        return others;
    }

    private @Nullable TurnHandle admit() {
        return this.pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> {
        });
    }

    @Test
    void closingLeavesNothingBehind() {
        this.holdDraws();
        this.tick(SPEED, HELD, OTHER);
        Threads.await(this.held);
        this.columns.close();
        this.tick(0, HELD, OTHER);
        assertEquals(new RandomTickProgress(0, 0, 0, 0, 0), this.columns.progress());
        this.columns.close();
    }
}
