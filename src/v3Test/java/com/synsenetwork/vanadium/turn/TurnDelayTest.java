package com.synsenetwork.vanadium.turn;

import com.synsenetwork.vanadium.live.Threads;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Who waits for a worker and for how long. Most tests hold the only worker in a turn, so that nothing happens but what
 * they do themselves, in its place too.
 */
@Timeout(60)
final class TurnDelayTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private static final Turn NOTHING = (_, _) -> {
    };

    /** An owner whose turn lasts until its gate opens. */
    private static final class Stall implements Turn, AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch gate = new CountDownLatch(1);
        private volatile int worker;

        /** Begins its turn on one of the workers, which has nothing else until {@link #close}. */
        private void hold(TurnPool pool) {
            admit(pool, TurnPriority.ORDINARY, 0, this).signal();
            await(this.entered, "the stall did not begin");
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            this.worker = worker;
            this.entered.countDown();
            await(this.gate, "the stall was not released");
        }

        /** Also when a check fails: the pool's close waits for the turn. */
        @Override
        public void close() {
            this.gate.countDown();
        }
    }

    @Test
    void aTurnOfAStuckHomeCountsAsAway() {
        try (TurnPool pool = pool(2, 128); Stall stall = new Stall()) {
            stall.hold(pool);

            CountDownLatch ran = new CountDownLatch(1);
            TurnHandle neighbour = admit(pool, TurnPriority.PLAYER, stall.worker, (_, _) -> ran.countDown());
            assertEquals(stall.worker, neighbour.home());
            neighbour.signal();
            await(ran, "the neighbour waits for the stuck turn");

            PoolUsage usage = pool.usage();
            assertEquals(1, usage.begunTurns(TurnPriority.PLAYER));
            assertEquals(1.0, usage.awayShare(TurnPriority.PLAYER));
            assertEquals(1, usage.begunTurns(TurnPriority.ORDINARY), "the stuck turn has begun as well");
            assertEquals(0, usage.turns(TurnPriority.ORDINARY));
        }
    }

    @Test
    void aWaitLastsFromTheSignalToTheTurn() {
        try (TurnPool pool = pool(1, 64); Stall stall = new Stall()) {
            stall.hold(pool);
            AtomicLong began = new AtomicLong();
            CountDownLatch ran = new CountDownLatch(1);
            TurnHandle owner = admit(pool, TurnPriority.PLAYER, 0, (_, _) -> {
                began.set(pool.now());
                ran.countDown();
            });
            assertNull(pool.longestWaiting(TurnPriority.PLAYER));

            long before = pool.now();
            owner.signal();
            long after = pool.now();
            TurnPool.@Nullable WaitingOwner waiting = pool.longestWaiting(TurnPriority.PLAYER);
            assertNotNull(waiting);
            assertSame(owner, waiting.handle());
            assertTrue(waiting.nanos() >= 0 && waiting.nanos() <= pool.now() - before);
            assertNull(pool.longestWaiting(TurnPriority.SESSION));
            assertEquals(0, pool.usage().begunTurns(TurnPriority.PLAYER), "a wait counts once it is over");

            long released = pool.now();
            stall.gate.countDown();
            await(ran, "the owner got no turn");
            PoolUsage usage = pool.usage();
            assertEquals(1, usage.begunTurns(TurnPriority.PLAYER));
            assertEquals(0.0, usage.awayShare(TurnPriority.PLAYER));
            long delay = usage.delayQuantile(TurnPriority.PLAYER, 1);
            assertTrue(delay >= released - after, "the wait is too short");
            assertTrue(delay <= DelayBuckets.last(DelayBuckets.of(began.get() - before)), "the wait is too long");
            assertNull(pool.longestWaiting(TurnPriority.PLAYER));
        }
    }

    /** The older one has the later slot, so the order of the slots doesn't answer. */
    @Test
    void theOldestIsNamedWhateverItsPlace() {
        try (TurnPool pool = pool(1, 64); Stall stall = new Stall()) {
            stall.hold(pool);
            TurnHandle younger = admit(pool, TurnPriority.SESSION, 0, NOTHING);
            TurnHandle older = admit(pool, TurnPriority.SESSION, 0, NOTHING);

            older.signal();
            long signalled = pool.now();
            await(() -> pool.now() > signalled, "the time stands still");
            younger.signal();
            assertSame(older, longest(pool, TurnPriority.SESSION));

            older.retire();
            assertSame(younger, longest(pool, TurnPriority.SESSION));
        }
    }

    @Test
    void signalsThatShareATurnWaitFromTheFirst() {
        try (TurnPool pool = pool(1, 64); Stall stall = new Stall()) {
            stall.hold(pool);
            TurnHandle owner = admit(pool, TurnPriority.PLAYER, 0, NOTHING);

            owner.signal();
            long since = owner.waitingSince();
            long signalled = pool.now();
            await(() -> pool.now() > signalled, "the time stands still");
            owner.signal();
            assertEquals(since, owner.waitingSince());

            assertSame(owner, pool.shard(0).take(TurnPriority.PLAYER));
            assertEquals(since, owner.endWait());
            assertEquals(TurnHandle.NOT_WAITING, owner.waitingSince());
        }
    }

    @Test
    void signalsDuringATurnWaitFromItsEnd() {
        try (TurnPool pool = pool(1, 64); Stall stall = new Stall()) {
            stall.hold(pool);
            TurnHandle owner = admit(pool, TurnPriority.PLAYER, 0, NOTHING);
            owner.signal();
            assertSame(owner, pool.shard(0).take(TurnPriority.PLAYER));
            owner.endWait();
            assertTrue(owner.begin());

            owner.signal();
            owner.signal();
            assertEquals(TurnHandle.NOT_WAITING, owner.waitingSince());
            assertNull(pool.longestWaiting(TurnPriority.PLAYER), "an owner waits for its own turn");

            long end = pool.now();
            assertTrue(owner.end(end));
            assertEquals(end, owner.waitingSince());
            assertSame(owner, longest(pool, TurnPriority.PLAYER));
        }
    }

    @Test
    void timersWaitOnceTheyHaveGoneOff() {
        try (TurnPool pool = pool(1, 64); Stall stall = new Stall()) {
            stall.hold(pool);
            TurnClock clock = new TurnClock(0, TimeUnit.HOURS.toNanos(1));
            clock.freeze();
            TurnHandle paused = admit(pool, TurnPriority.PLAYER, 0, NOTHING);
            paused.scheduleSlot(clock, 1);
            TurnHandle due = admit(pool, TurnPriority.SESSION, 0, NOTHING);
            due.schedule(System.nanoTime());
            assertNull(pool.longestWaiting(TurnPriority.PLAYER));
            assertNull(pool.longestWaiting(TurnPriority.SESSION), "no worker has seen the timer go off");

            long swept = pool.now();
            pool.shard(0).sweepTimers(swept + 2 * TimerWheel.TICK_NANOS);
            assertTrue(due.waitingSince() >= swept);
            assertSame(due, longest(pool, TurnPriority.SESSION));
            assertNull(pool.longestWaiting(TurnPriority.PLAYER), "the clock is frozen");

            clock.resume();
            long resumed = pool.now();
            pool.signalAll();
            assertTrue(paused.waitingSince() >= resumed, "the pause counts as a wait");
            assertSame(paused, longest(pool, TurnPriority.PLAYER));
        }
    }

    @Test
    void anOwnerThatRetiresBeforeItsTurnNeitherWaitsNorCounts() {
        try (TurnPool pool = pool(1, 64); Stall stall = new Stall()) {
            stall.hold(pool);
            TurnHandle owner = admit(pool, TurnPriority.PLAYER, 0, NOTHING);
            owner.signal();
            owner.retire();
            assertNull(pool.longestWaiting(TurnPriority.PLAYER));

            stall.gate.countDown();
            await(() -> pool.ownerCount() == 1, "the retired owner still has its place");
            assertEquals(0, pool.usage().begunTurns(TurnPriority.PLAYER));
        }
    }

    @Test
    void nobodyWaitsForAPoolThatCloses() {
        TurnPool pool = pool(1, 64);
        Thread closer = new Thread(pool::close);
        try (Stall stall = new Stall()) {
            stall.hold(pool);
            TurnHandle owner = admit(pool, TurnPriority.PLAYER, 0, NOTHING);
            owner.signal();
            assertSame(owner, longest(pool, TurnPriority.PLAYER));

            closer.start();
            await(pool::isClosed, "the pool did not begin to close");
            assertNull(pool.longestWaiting(TurnPriority.PLAYER));
        }
        Threads.join(closer, LIMIT);
    }

    /** A wait from before the last turn would make an owner that is served all the time look stuck. */
    @Test
    void noWaitOutlivesTheTurnThatEndedIt() {
        AtomicInteger runs = new AtomicInteger();
        TurnPool pool = pool(2, 128);
        try (pool) {
            AtomicLong began = new AtomicLong();
            TurnHandle owner = admit(pool, TurnPriority.PLAYER, 0, (_, _) -> {
                began.set(pool.now());
                runs.incrementAndGet();
            });
            Threads.runTogether(3, LIMIT, index -> {
                for (int i = 0; i < 100_000; i++) {
                    if (index > 0) {
                        owner.signal();
                        continue;
                    }

                    long lastBegan = began.get();
                    long since = owner.waitingSince();
                    assertTrue(since == TurnHandle.NOT_WAITING || since >= lastBegan, "a wait is over and still seen");
                }
            });
        }

        assertEquals(runs.get(), pool.usage().begunTurns(TurnPriority.PLAYER));
        assertEquals(runs.get(), pool.usage().turns(TurnPriority.PLAYER));
    }

    @Test
    void ownersThatRetireWhileTheyAreSignalledLeaveNoWait() {
        int owners = 4096;
        AtomicInteger runs = new AtomicInteger();
        TurnPool pool = pool(2, owners);
        try (pool) {
            TurnHandle[] handles = new TurnHandle[owners];
            for (int i = 0; i < owners; i++) {
                handles[i] = admit(pool, TurnPriority.PLAYER, i % 2, (_, _) -> runs.incrementAndGet());
            }

            Threads.runTogether(2, LIMIT, index -> {
                for (TurnHandle handle : handles) {
                    if (index == 0) {
                        handle.signal();
                    } else {
                        handle.retire();
                    }
                }
            });
            await(() -> pool.ownerCount() == 0, "a retired owner still has its place");
            assertNull(pool.longestWaiting(TurnPriority.PLAYER));
            assertFalse(handles[0].signal());
        }
        assertEquals(runs.get(), pool.usage().begunTurns(TurnPriority.PLAYER));
    }

    private static TurnPool pool(int workers, int capacity) {
        return new TurnPool(workers, capacity, workers, (_, thrown) -> {
            throw new AssertionError("a turn failed", thrown);
        });
    }

    private static TurnHandle admit(TurnPool pool, TurnPriority priority, int home, Turn turn) {
        return Objects.requireNonNull(pool.admit(priority, home, turn), "the pool is full");
    }

    private static TurnHandle longest(TurnPool pool, TurnPriority priority) {
        return Objects.requireNonNull(pool.longestWaiting(priority), "nobody waits").handle();
    }
}
