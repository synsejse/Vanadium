package com.synsenetwork.vanadium.turn;

import com.synsenetwork.vanadium.live.Threads;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A {@link TurnPool} with a {@link WorkerPlacement}: two nodes with two workers each, unless a test says otherwise. */
@Timeout(60)
final class PlacedPoolTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private static final int WORKERS = 4;

    /** Keeps every worker of a pool in a turn until it is released. */
    private static final class Stalls implements AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(WORKERS);
        private final CountDownLatch[] gates = new CountDownLatch[WORKERS];

        private Stalls(TurnPool pool) {
            for (int i = 0; i < WORKERS; i++) {
                this.gates[i] = new CountDownLatch(1);
            }
            for (int home = 0; home < WORKERS; home++) {
                admit(pool, home, (_, worker) -> {
                    this.entered.countDown();
                    await(this.gates[worker], "the stall was not released");
                }).signal();
            }
            await(this.entered, "a worker did not stall");
        }

        private void release(int worker) {
            this.gates[worker].countDown();
        }

        /** Also when a check fails: the pool's close waits for the turns. */
        @Override
        public void close() {
            for (int worker = 0; worker < WORKERS; worker++) {
                this.release(worker);
            }
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    private TurnPool pool(WorkerPlacement placement) {
        return TurnPool.placed(placement, placement.workerCount() * Long.SIZE, 1,
                (_, thrown) -> this.failure.set(thrown));
    }

    private static TurnHandle admit(TurnPool pool, int home, Turn turn) {
        return Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, home, turn), "the pool is full");
    }

    /** One worker is free. The others' owners were ready in the opposite order. */
    @Test
    void takesFromItsNodeFirstAndCountsWhatItTakesFromOthers() {
        try (TurnPool pool = this.pool(new FakePlacement(0, 0, 1, 1)); Stalls stalls = new Stalls(pool)) {
            long remoteBefore = pool.remoteTurns(TurnPriority.ORDINARY);
            Queue<Integer> homes = new ConcurrentLinkedQueue<>();
            CountDownLatch ran = new CountDownLatch(WORKERS);
            for (int home : new int[] {3, 2, 0, 1}) {
                admit(pool, home, (handle, _) -> {
                    homes.add(handle.home());
                    ran.countDown();
                }).signal();
            }

            stalls.release(1);
            await(ran, "an owner waits for its home");
            assertEquals(List.of(1, 0, 3, 2), List.copyOf(homes));
            assertEquals(2, pool.remoteTurns(TurnPriority.ORDINARY) - remoteBefore);
            assertEquals(0, pool.remoteTurns(TurnPriority.PLAYER));
        }
        assertNull(this.failure.get());
    }

    /** The other node always has work of its own, so that no search ever gets across. */
    @Test
    void aBusyNodeServesOneThatIsStuck() {
        this.checkStuckWorkers(0, 1);
        this.checkStuckWorkers(2, 3);
    }

    @Test
    void oneFreeWorkerServesEveryStuckOne() {
        this.checkStuckWorkers(1, 2, 3);
    }

    /** Signals and timers of the stuck workers' homes are served by the others, which never run out of work. */
    private void checkStuckWorkers(int... stuck) {
        try (TurnPool pool = this.pool(new FakePlacement(0, 0, 1, 1)); Stalls stalls = new Stalls(pool)) {
            List<Integer> stuckWorkers = Arrays.stream(stuck).boxed().toList();
            CountDownLatch signalled = new CountDownLatch(stuck.length);
            CountDownLatch due = new CountDownLatch(stuck.length);
            for (int home = 0; home < WORKERS; home++) {
                if (!stuckWorkers.contains(home)) {
                    admit(pool, home, (handle, _) -> handle.signal()).signal();
                    continue;
                }
                admit(pool, home, (_, _) -> signalled.countDown()).signal();
                admit(pool, home, (_, _) -> due.countDown())
                        .schedule(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5));
            }

            for (int worker = 0; worker < WORKERS; worker++) {
                if (!stuckWorkers.contains(worker)) {
                    stalls.release(worker);
                }
            }
            await(signalled, "an owner waits for its node");
            await(due, "a timer waits for its node");
        }
        assertNull(this.failure.get());
    }

    @Test
    void everyWorkerIsInPlaceBeforeThePoolIsThere() {
        AtomicReferenceArray<@Nullable Thread> threads = new AtomicReferenceArray<>(WORKERS);
        WorkerPlacement placement = new FakePlacement(0, 0, 1, 1) {
            @Override
            public void enter(int worker) {
                assertTrue(threads.compareAndSet(worker, null, Thread.currentThread()), "a worker came twice");
            }
        };

        try (TurnPool pool = this.pool(placement)) {
            assertTrue(pool.isPlaced());
            for (int worker = 0; worker < WORKERS; worker++) {
                assertNotNull(threads.get(worker), "worker " + worker);
            }
            AtomicReference<@Nullable Thread> ranOn = new AtomicReference<>();
            AtomicReference<@Nullable Integer> ranAs = new AtomicReference<>();
            admit(pool, 2, (_, worker) -> {
                ranAs.set(worker);
                ranOn.set(Thread.currentThread());
            }).signal();
            await(() -> ranOn.get() != null, "no turn ran");
            assertSame(threads.get(Objects.requireNonNull(ranAs.get())), ranOn.get());
        }
        assertNull(this.failure.get());
    }

    /** The others got their places, and look for work when the pool gives up. */
    @Test
    void aWorkerWithoutItsPlaceEndsAllOfThem() {
        IllegalStateException refused = new IllegalStateException("no such CPU");
        AtomicReferenceArray<@Nullable Thread> threads = new AtomicReferenceArray<>(WORKERS);
        WorkerPlacement placement = new FakePlacement(0, 0, 1, 1) {
            @Override
            public void enter(int worker) {
                threads.set(worker, Thread.currentThread());
                if (worker == 2) {
                    throw refused;
                }
            }
        };

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> this.pool(placement).close());
        assertSame(refused, thrown.getCause());
        assertTrue(thrown.getMessage().contains("no such CPU"), thrown.getMessage());
        for (int worker = 0; worker < WORKERS; worker++) {
            assertFalse(Objects.requireNonNull(threads.get(worker)).isAlive(), "worker " + worker + " is left");
        }
        assertNull(this.failure.get(), "no turn failed");
    }

    /** An interrupt is for whoever started the pool, and not lost. */
    @Test
    void anInterruptDoesNotEndTheStart() {
        CountDownLatch entering = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicReference<@Nullable Boolean> interrupted = new AtomicReference<>();
        WorkerPlacement placement = new FakePlacement(0) {
            @Override
            public void enter(int worker) {
                entering.countDown();
                await(gate, "the place was not released");
            }
        };
        Thread starter = new Thread(() -> {
            try (TurnPool _ = this.pool(placement)) {
                interrupted.set(Thread.interrupted());
            }
        });

        starter.start();
        try {
            await(entering, "the worker did not start");
            starter.interrupt();
        } finally {
            gate.countDown();
        }
        Threads.join(starter, LIMIT);
        assertEquals(true, interrupted.get());
    }

    @Test
    void aPoolWithoutPlacesKnowsNoNodes() {
        try (TurnPool pool = new TurnPool(2, 128, 1, (_, thrown) -> this.failure.set(thrown))) {
            assertFalse(pool.isPlaced());
            assertThrows(IllegalStateException.class, () -> pool.remoteTurns(TurnPriority.ORDINARY));
        }
    }
}
