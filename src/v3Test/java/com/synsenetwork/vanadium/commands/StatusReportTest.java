package com.synsenetwork.vanadium.commands;

import com.synsenetwork.vanadium.turn.PoolUsage;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lines about the workers, from a pool without a Minecraft server. */
@Timeout(60)
final class StatusReportTest {
    private static final long TICK_NANOS = 50_000_000;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** An owner whose turn lasts until its gate opens. */
    private static final class Stall implements Turn, AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch gate = new CountDownLatch(1);

        @Override
        public void run(TurnHandle handle, int worker) {
            this.entered.countDown();
            await(this.gate, "the stall was not released");
        }

        /** Also when a check fails: the pool's close waits for the turn. */
        @Override
        public void close() {
            this.gate.countDown();
        }

        @Override
        public String toString() {
            return "a villager that thinks";
        }
    }

    private static TurnPool pool() {
        return new TurnPool(2, 128, 1, (_, _) -> {
        });
    }

    private static void begin(TurnPool pool, Stall stall) {
        Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, 0, stall)).signal();
        await(stall.entered, "the stall did not begin");
    }

    private static String running(TurnPool.RunningTurn... turns) {
        return StatusReport.running(List.of(turns), TICK_NANOS).getString();
    }

    @Test
    void namesTheLongestTurnAndItsWorker() {
        try (TurnPool pool = pool(); Stall slow = new Stall()) {
            TurnHandle slowOwner = Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, 0, slow));
            TurnHandle other = Objects.requireNonNull(pool.admit(TurnPriority.SESSION, 0, (_, _) -> {
            }));
            TurnPool.RunningTurn quick = new TurnPool.RunningTurn(0, other, 41_700_000, Thread.currentThread());
            TurnPool.RunningTurn stuck = new TurnPool.RunningTurn(1, slowOwner, 5_200_000_000L, Thread.currentThread());

            assertEquals("Running now: no turn", running());
            assertEquals("Running now: 2 · longest 5.2 s on worker 2: a villager that thinks (ORDINARY, home worker 1)",
                    running(quick, stuck));
            String alone = running(quick);
            assertTrue(alone.startsWith("Running now: 1 · longest 41.7 ms on worker 1: "), alone);
        }
    }

    @Test
    void countsWhoWaitsForAWorker() {
        try (TurnPool pool = pool(); Stall first = new Stall(); Stall second = new Stall()) {
            begin(pool, first);
            begin(pool, second);
            for (TurnPriority priority : TurnPriority.values()) {
                Objects.requireNonNull(pool.admit(priority, 1, (_, _) -> {
                })).signal();
            }

            assertEquals("Waiting for a worker: 3, and 1 with long work · 6 admitted",
                    StatusReport.waiting(pool).getString());
        }
    }

    @Test
    void saysHowManyWorkersWereUsed() {
        try (TurnPool pool = pool(); Stall stall = new Stall()) {
            begin(pool, stall);
            PoolUsage usage = pool.usage();

            String line = StatusReport.workers(pool, usage, "the start").getString();
            assertTrue(line.startsWith("Workers: 2 (up to 1 for long work) · on average "), line);
            assertTrue(line.contains(" busy, 1 used, in the "), line);
            assertTrue(line.endsWith(" s since the start"), line);
        }
    }
}
