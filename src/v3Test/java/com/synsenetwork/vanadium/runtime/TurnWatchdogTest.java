package com.synsenetwork.vanadium.runtime;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
final class TurnWatchdogTest {
    private static final long LIMIT_SECONDS = 30;

    /** An owner whose turn lasts until its gate opens. */
    private static final class Stall implements Turn, AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch gate = new CountDownLatch(1);

        @Override
        public void run(TurnHandle handle, int worker) {
            this.entered.countDown();
            try {
                assertTrue(this.gate.await(LIMIT_SECONDS, TimeUnit.SECONDS), "the stall was not released");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }

        void release() {
            this.gate.countDown();
        }

        /** Also when a check fails: the pool's close waits for the turn. */
        @Override
        public void close() {
            this.release();
        }

        @Override
        public String toString() {
            return "a villager that thinks";
        }
    }

    private final List<String> reports = new ArrayList<>();

    private static TurnPool pool() {
        return new TurnPool(2, 128, 1, (_, _) -> {
        });
    }

    private static void begin(TurnPool pool, TurnPriority priority, Stall stall) throws InterruptedException {
        Objects.requireNonNull(pool.admit(priority, 0, stall)).signal();
        assertTrue(stall.entered.await(LIMIT_SECONDS, TimeUnit.SECONDS), "the stall did not begin");
    }

    @Test
    void reportsAStalledTurnOnceAndItsRelease() throws InterruptedException {
        try (TurnPool pool = pool(); Stall stall = new Stall()) {
            begin(pool, TurnPriority.ORDINARY, stall);
            TurnWatchdog watchdog = new TurnWatchdog(pool::runningTurns, this.reports::add, 0, Long.MAX_VALUE);
            watchdog.poll();
            watchdog.poll();
            assertEquals(1, this.reports.size(), this.reports.toString());
            String report = this.reports.getFirst();
            assertTrue(report.contains("a villager that thinks (ORDINARY, home worker 1)"), report);
            assertTrue(report.contains("TurnWatchdogTest$Stall.run"), report);

            stall.release();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
            while (!pool.runningTurns().isEmpty()) {
                assertTrue(System.nanoTime() - deadline < 0, "the turn did not end");
                Thread.onSpinWait();
            }
            watchdog.poll();
            watchdog.poll();
            assertEquals(2, this.reports.size(), this.reports.toString());
            assertTrue(this.reports.getLast().contains("free again"), this.reports.getLast());
        }
    }

    @Test
    void turnsWithinTheirLimitAreNotReported() throws InterruptedException {
        try (TurnPool pool = pool(); Stall ordinary = new Stall(); Stall background = new Stall()) {
            TurnWatchdog watchdog = new TurnWatchdog(pool::runningTurns, this.reports::add, 0, Long.MAX_VALUE);
            watchdog.poll();
            begin(pool, TurnPriority.BACKGROUND, background);
            watchdog.poll();
            assertEquals(List.of(), this.reports);

            begin(pool, TurnPriority.ORDINARY, ordinary);
            watchdog.poll();
            assertEquals(1, this.reports.size(), this.reports.toString());
        }
    }

    /** What the server gets to hear of a turn that throws, also if its owner can't even say who it is. */
    @Test
    void aFailureNamesItsOwnerAndKeepsWhatWasThrown() throws Exception {
        IllegalStateException thrown = new IllegalStateException("test");
        CompletableFuture<TurnFailure> failure = new CompletableFuture<>();
        Turn broken = new Turn() {
            @Override
            public void run(TurnHandle handle, int worker) {
                throw thrown;
            }

            @Override
            public String toString() {
                throw new UnsupportedOperationException("no name");
            }
        };
        try (TurnPool pool = new TurnPool(1, 64, 1,
                (handle, cause) -> failure.complete(TurnFailure.of(handle, 7, cause)))) {
            Objects.requireNonNull(pool.admit(TurnPriority.PLAYER, 0, broken)).signal();
            TurnFailure failed = failure.get(LIMIT_SECONDS, TimeUnit.SECONDS);
            assertSame(thrown, failed.thrown());
            assertEquals(7, failed.slot());
            assertEquals("Vanadium-Turn-1", failed.worker());
            assertTrue(failed.owner().contains("no name"), failed.owner());
            assertTrue(failed.owner().contains("PLAYER"), failed.owner());
        }
    }
}
