package com.synsenetwork.vanadium.turn;

import com.synsenetwork.vanadium.live.Threads;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
final class TurnPoolTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** An owner whose turn lasts until its gate opens. */
    private static final class Stall implements Turn, AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final AtomicInteger turns = new AtomicInteger();
        volatile int worker;

        @Override
        public void run(TurnHandle handle, int worker) {
            this.turns.incrementAndGet();
            this.worker = worker;
            this.entered.countDown();
            await(this.gate, "the stall was not released");
        }

        /** Lets the turn end, also when a check fails: the pool's close waits for it. */
        @Override
        public void close() {
            this.gate.countDown();
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    /** The 100 ms test without the 100 ms: everything here happens before the long turn ends. */
    @Test
    void neighboursGoOnWhileATurnIsStuckOnTheirWorker() {
        try (TurnPool pool = this.pool(2); Stall stall = new Stall()) {
            TurnHandle stuck = admit(pool, TurnPriority.ORDINARY, 0, stall);
            stuck.signal();
            await(stall.entered, "the stall did not begin");

            AtomicInteger turns = new AtomicInteger();
            TurnHandle neighbour = admit(pool, TurnPriority.ORDINARY, stall.worker,
                    (handle, worker) -> turns.incrementAndGet());
            assertEquals(stall.worker, neighbour.home());
            for (int i = 1; i <= 100; i++) {
                int expected = i;
                neighbour.signal();
                await(() -> turns.get() == expected, "the neighbour waits for the stuck turn");
            }

            // Its own signals wait for the end of its turn, and share the next one.
            assertTrue(stuck.signal());
            assertTrue(stuck.signal());
            assertEquals(1, stall.turns.get());
            List<TurnPool.RunningTurn> running = pool.runningTurns();
            assertTrue(running.stream().anyMatch(turn -> turn.handle() == stuck && turn.worker() == stall.worker));

            stall.gate.countDown();
            await(() -> stall.turns.get() == 2, "the signals during the turn were lost");
        }
        assertNull(this.failure.get());
    }

    /** The other worker always has work of its own, so it has to visit the home of the stuck one. */
    @Test
    void aBusyWorkerServesTheHomeOfAStuckOne() {
        try (TurnPool pool = this.pool(2); Stall stall = new Stall()) {
            admit(pool, TurnPriority.ORDINARY, 0, stall).signal();
            await(stall.entered, "the stall did not begin");

            int home = stall.worker;
            admit(pool, TurnPriority.ORDINARY, 1 - home, (handle, worker) -> handle.signal()).signal();
            admit(pool, TurnPriority.ORDINARY, home, (handle, worker) -> handle.signal()).signal();
            CountDownLatch signalled = new CountDownLatch(1);
            CountDownLatch due = new CountDownLatch(1);
            admit(pool, TurnPriority.ORDINARY, home, (handle, worker) -> signalled.countDown()).signal();
            admit(pool, TurnPriority.ORDINARY, home, (handle, worker) -> due.countDown())
                    .schedule(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5));

            await(signalled, "an owner waits for its home");
            await(due, "a timer waits for its home");
        }
        assertNull(this.failure.get());
    }

    /**
     * Several threads leave something for a few owners. Each arrival has a turn after it, and no two turns of an owner
     * overlap: its plain counter would miss some.
     */
    @Test
    void arrivalsThatRaceTurnsAreNeitherLostNorRunTwiceAtOnce() {
        int producers = 4;
        int perProducer = 20_000;
        int owners = 3;
        AtomicBoolean overlapped = new AtomicBoolean();
        long[] taken = new long[owners * 16];
        AtomicLong handled = new AtomicLong();

        try (TurnPool pool = this.pool(4)) {
            List<Queue<Integer>> inboxes = List.of(new ConcurrentLinkedQueue<>(), new ConcurrentLinkedQueue<>(),
                    new ConcurrentLinkedQueue<>());
            TurnHandle[] handles = new TurnHandle[owners];
            for (int i = 0; i < owners; i++) {
                int owner = i;
                AtomicInteger inside = new AtomicInteger();
                handles[i] = admit(pool, TurnPriority.ORDINARY, i, (handle, worker) -> {
                    if (inside.incrementAndGet() != 1) {
                        overlapped.set(true);
                    }
                    while (inboxes.get(owner).poll() != null) {
                        taken[owner * 16]++;
                        handled.incrementAndGet();
                    }
                    inside.decrementAndGet();
                });
            }

            Threads.runTogether(producers, LIMIT, producer -> {
                for (int i = 0; i < perProducer; i++) {
                    int owner = (producer + i) % owners;
                    inboxes.get(owner).add(i);
                    handles[owner].signal();
                }
            });
            await(() -> handled.get() == (long) producers * perProducer, "an arrival was lost");
        }

        assertFalse(overlapped.get());
        assertEquals((long) producers * perProducer, taken[0] + taken[16] + taken[32]);
        assertNull(this.failure.get());
    }

    /** One arrival at a time, so that each meets workers that are about to sleep. */
    @Test
    void aSignalReachesWorkersThatAreAboutToPark() {
        try (TurnPool pool = this.pool(3)) {
            Threads.runTogether(2, LIMIT, index -> {
                AtomicInteger turns = new AtomicInteger();
                TurnHandle handle = admit(pool, TurnPriority.PLAYER, index, (self, worker) -> turns.incrementAndGet());
                for (int i = 1; i <= 10_000; i++) {
                    int expected = i;
                    handle.signal();
                    await(() -> turns.get() >= expected, "a wake-up was lost");
                }
            });
        }
        assertNull(this.failure.get());
    }

    /** Further away than the wheel reaches, so its entry moves on the way. */
    @Test
    void aTimerGoesOffInTheEndAndNeverEarly() {
        try (TurnPool pool = this.pool(2)) {
            long time = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            AtomicBoolean early = new AtomicBoolean();
            CountDownLatch ran = new CountDownLatch(1);
            admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> {
                early.set(System.nanoTime() - time < 0);
                ran.countDown();
            }).schedule(time);

            await(ran, "a timer did not go off");
            assertFalse(early.get());
        }
        assertNull(this.failure.get());
    }

    @Test
    void theEarliestTimeAskedForCounts() {
        try (TurnPool pool = this.pool(1)) {
            CountDownLatch ran = new CountDownLatch(1);
            TurnHandle handle = admit(pool, TurnPriority.ORDINARY, 0, (self, worker) -> ran.countDown());

            handle.schedule(System.nanoTime() + TimeUnit.HOURS.toNanos(1));
            handle.schedule(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(10));
            handle.schedule(System.nanoTime() + TimeUnit.HOURS.toNanos(2));

            await(ran, "the earlier timer did not go off");
        }
    }

    @Test
    void anOwnerFollowsTheSlotsWhileAnotherIsStuck() {
        try (TurnPool pool = this.pool(2); Stall stall = new Stall()) {
            admit(pool, TurnPriority.ORDINARY, 0, stall).signal();
            await(stall.entered, "the stall did not begin");

            TurnClock clock = new TurnClock(0, TimeUnit.MILLISECONDS.toNanos(5));
            AtomicLong last = new AtomicLong();
            TurnHandle mob = admit(pool, TurnPriority.ORDINARY, stall.worker, (handle, worker) -> {
                last.accumulateAndGet(clock.slot(), Math::max);
                handle.scheduleSlot(clock, last.get() + 1);
            });
            mob.signal();
            await(() -> last.get() >= 5, "the slots stopped");

            clock.freeze();
            pool.signalAll();
            clock.resume();
            long frozenAt = last.get();
            pool.signalAll();
            await(() -> last.get() > frozenAt + 2, "nobody went on after the freeze");
        }
        assertNull(this.failure.get());
    }

    @Test
    void everyPriorityGetsItsTurnsOnOneWorker() {
        try (TurnPool pool = this.pool(1)) {
            TurnPriority[] priorities = TurnPriority.values();
            AtomicInteger[] turns = new AtomicInteger[priorities.length];
            for (TurnPriority priority : priorities) {
                AtomicInteger count = new AtomicInteger();
                turns[priority.ordinal()] = count;
                admit(pool, priority, 0, (handle, worker) -> {
                    count.incrementAndGet();
                    handle.signal();
                }).signal();
            }

            for (TurnPriority priority : priorities) {
                await(() -> turns[priority.ordinal()].get() >= 100, priority + " got no turns");
            }
        }
        assertNull(this.failure.get());
    }

    @Test
    void backgroundWorkLeavesAWorkerFree() {
        try (TurnPool pool = new TurnPool(2, 128, 1, (handle, thrown) -> this.failure.set(thrown));
                Stall first = new Stall(); Stall second = new Stall()) {
            admit(pool, TurnPriority.BACKGROUND, 0, first).signal();
            await(first.entered, "the background turn did not begin");
            admit(pool, TurnPriority.BACKGROUND, 1, second).signal();

            CountDownLatch ran = new CountDownLatch(1);
            admit(pool, TurnPriority.ORDINARY, 1, (handle, worker) -> ran.countDown()).signal();
            await(ran, "background work took every worker");
            assertEquals(0, second.turns.get());

            first.gate.countDown();
            await(second.entered, "the end of a background turn did not let the next one begin");
        }
        assertNull(this.failure.get());
    }

    @Test
    void aFullPoolAdmitsNobodyUntilAnOwnerRetires() {
        try (TurnPool pool = this.pool(2)) {
            TurnHandle[] handles = new TurnHandle[128];
            for (int i = 0; i < handles.length; i++) {
                // All want the same home, and half of them get the other.
                handles[i] = admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> {
                });
                assertEquals(i < 64 ? 0 : 1, handles[i].home());
            }
            assertNull(pool.admit(TurnPriority.ORDINARY, 0, (handle, worker) -> {
            }));

            handles[70].retire();
            handles[70].retire();
            assertFalse(handles[70].signal());

            CountDownLatch ran = new CountDownLatch(1);
            admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> ran.countDown()).signal();
            await(ran, "the freed place got no turns");
            assertNull(pool.admit(TurnPriority.ORDINARY, 0, (handle, worker) -> {
            }));
        }
    }

    /** As many places as a server has, and few owners, which come and go: signals and timers find each of them. */
    @Test
    void aFewOwnersOfALargePoolGetTheirTurns() {
        int owners = 16;
        TurnPriority[] priorities = TurnPriority.values();
        try (TurnPool pool = new TurnPool(4, 1 << 16, 1, (handle, thrown) -> this.failure.set(thrown))) {
            for (int round = 0; round < 200; round++) {
                CountDownLatch ran = new CountDownLatch(owners);
                TurnHandle[] handles = new TurnHandle[owners];
                for (int i = 0; i < owners; i++) {
                    AtomicBoolean first = new AtomicBoolean(true);
                    handles[i] = admit(pool, priorities[i % priorities.length], i / priorities.length,
                            (handle, worker) -> {
                                if (first.getAndSet(false)) {
                                    ran.countDown();
                                }
                            });
                }

                for (int i = 0; i < owners; i++) {
                    if ((i + round) % 3 == 0) {
                        handles[i].schedule(System.nanoTime() + TimerWheel.TICK_NANOS);
                    } else {
                        handles[i].signal();
                    }
                }
                await(ran, "an owner got no turn");
                for (TurnHandle handle : handles) {
                    handle.retire();
                }
            }
        }
        assertNull(this.failure.get());
    }

    @Test
    void anOwnerThatRetiresInItsTurnHasNoOther() {
        try (TurnPool pool = this.pool(2); Stall stall = new Stall()) {
            TurnHandle handle = admit(pool, TurnPriority.ORDINARY, 0, stall);
            handle.signal();
            await(stall.entered, "the stall did not begin");
            handle.signal();
            handle.retire();
            assertFalse(handle.signal());

            stall.gate.countDown();
            await(() -> pool.runningTurns().isEmpty(), "the turn did not end");
            assertEquals(1, stall.turns.get());
        }
    }

    @Test
    void aFailureIsReportedAndEndsOnlyItsOwner() {
        AtomicReference<@Nullable TurnHandle> failed = new AtomicReference<>();
        IllegalStateException thrown = new IllegalStateException("for the test");
        try (TurnPool pool = new TurnPool(1, 64, 1, (handle, t) -> {
            this.failure.set(t);
            failed.set(handle);
        })) {
            TurnHandle broken = admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> {
                throw thrown;
            });
            broken.signal();
            await(() -> failed.get() != null, "the failure was not reported");
            assertSame(broken, failed.get());
            assertSame(thrown, this.failure.get());
            assertFalse(broken.signal());

            CountDownLatch ran = new CountDownLatch(1);
            admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> ran.countDown()).signal();
            await(ran, "the worker ended with the failed turn");
        }
    }

    @Test
    void closeWaitsForTheTurnThatRunsAndBeginsNoOther() {
        TurnPool pool = this.pool(1);
        AtomicInteger later = new AtomicInteger();
        Thread closer = new Thread(pool::close);
        try (Stall stall = new Stall()) {
            admit(pool, TurnPriority.ORDINARY, 0, stall).signal();
            await(stall.entered, "the stall did not begin");
            TurnHandle waiting = admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> later.incrementAndGet());
            waiting.signal();

            closer.start();
            await(pool::isClosed, "the pool did not begin to close");
            await(() -> closer.getState() == Thread.State.WAITING, "close did not wait for the turn");
            assertFalse(waiting.signal());
            assertNull(pool.admit(TurnPriority.ORDINARY, 0, stall));
        }

        Threads.join(closer, LIMIT);
        pool.close();
        assertEquals(0, later.get());
        assertEquals(List.of(), pool.runningTurns());
    }

    @Test
    void closeEndsWorkersThatSleep() {
        TurnPool pool = this.pool(4);
        admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> {
        }).schedule(System.nanoTime() + TimeUnit.HOURS.toNanos(1));

        Thread closer = new Thread(pool::close);
        closer.start();
        Threads.join(closer, LIMIT);
    }

    @Test
    @SuppressWarnings("try") // The explicit close from the worker is what the test exercises.
    void aTurnCannotCloseItsOwnPool() {
        try (TurnPool pool = this.pool(1)) {
            admit(pool, TurnPriority.ORDINARY, 0, (handle, worker) -> pool.close()).signal();
            await(() -> this.failure.get() != null, "the pool closed from within");
            assertInstanceOf(IllegalStateException.class, this.failure.get());
            assertFalse(pool.isClosed());
        }
    }

    /** The other pool has more workers, so its worker's number is none of this one's. */
    @Test
    void aTurnCanCloseAnotherPool() {
        try (TurnPool pool = this.pool(3)) {
            TurnPool other = this.pool(1);
            // All three at once, so that the last worker is among them.
            CountDownLatch together = new CountDownLatch(3);
            CountDownLatch closed = new CountDownLatch(3);
            for (int home = 0; home < 3; home++) {
                admit(pool, TurnPriority.ORDINARY, home, (handle, worker) -> {
                    together.countDown();
                    await(together, "the turns did not run at once");
                    other.close();
                    closed.countDown();
                }).signal();
            }

            await(closed, "the other pool did not close");
            assertTrue(other.isClosed());
            assertFalse(pool.isClosed());
        }
        assertNull(this.failure.get());
    }

    @Test
    void rejectsWorkersThatDoNotExist() {
        assertThrows(IllegalArgumentException.class, () -> this.pool(0));
        assertThrows(IllegalArgumentException.class, () -> new TurnPool(2, 64, 3, (handle, thrown) -> {
        }));
        try (TurnPool pool = this.pool(2)) {
            Turn nothing = (handle, worker) -> {
            };
            assertThrows(IllegalArgumentException.class, () -> pool.admit(TurnPriority.ORDINARY, 2, nothing));
        }
    }

    /** The time of a turn counts before it ends, and the turns of others count meanwhile. */
    @Test
    void usageShowsATurnThatIsStuckAndThoseThatEnd() {
        try (TurnPool pool = this.pool(2); Stall stall = new Stall()) {
            TurnHandle stuck = admit(pool, TurnPriority.ORDINARY, 0, stall);
            stuck.signal();
            await(stall.entered, "the stall did not begin");
            PoolUsage before = pool.usage();
            assertEquals(0, before.turns(TurnPriority.ORDINARY));
            assertEquals(1, before.usedWorkers());

            TurnHandle neighbour = admit(pool, TurnPriority.PLAYER, stall.worker, (handle, worker) -> {
            });
            for (int i = 1; i <= 10; i++) {
                int expected = i;
                neighbour.signal();
                await(() -> pool.usage().turns(TurnPriority.PLAYER) == expected, "an ended turn was not counted");
            }
            PoolUsage recent = pool.usage().since(before);
            assertEquals(10, recent.turns(TurnPriority.PLAYER));
            assertEquals(0, recent.turns(TurnPriority.ORDINARY));
            assertEquals(2, recent.usedWorkers());

            stall.gate.countDown();
            await(() -> pool.usage().turns(TurnPriority.ORDINARY) == 1, "the stuck turn was not counted");
        }
        assertNull(this.failure.get());
    }

    @Test
    void countsOwnersAndThoseThatWait() {
        try (TurnPool pool = this.pool(1); Stall stall = new Stall()) {
            assertEquals(0, pool.ownerCount());
            admit(pool, TurnPriority.ORDINARY, 0, stall).signal();
            await(stall.entered, "the stall did not begin");

            CountDownLatch ran = new CountDownLatch(2);
            TurnHandle[] waiting = new TurnHandle[2];
            for (int i = 0; i < waiting.length; i++) {
                waiting[i] = admit(pool, TurnPriority.SESSION, 0, (handle, worker) -> ran.countDown());
                waiting[i].signal();
                waiting[i].signal();
            }
            assertEquals(3, pool.ownerCount());
            assertEquals(2, pool.waitingOwners(TurnPriority.SESSION));
            assertEquals(0, pool.waitingOwners(TurnPriority.ORDINARY));

            stall.gate.countDown();
            await(ran, "a waiting owner got no turn");
            assertEquals(0, pool.waitingOwners(TurnPriority.SESSION));
            waiting[0].retire();
            await(() -> pool.ownerCount() == 2, "the retired owner still counts");
        }
        assertNull(this.failure.get());
    }

    /** With place for 64 owners per worker. */
    private TurnPool pool(int workers) {
        return new TurnPool(workers, workers * 64, workers,
                (handle, thrown) -> this.failure.set(thrown));
    }

    private static TurnHandle admit(TurnPool pool, TurnPriority priority, int home, Turn turn) {
        return Objects.requireNonNull(pool.admit(priority, home, turn), "the pool is full");
    }
}
