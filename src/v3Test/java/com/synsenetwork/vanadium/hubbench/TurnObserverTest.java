package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.turn.PoolUsage;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import com.synsenetwork.vanadium.turn.WorkerPlacement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the result says of the waits for a worker and of turns on other NUMA nodes, from a pool without a Minecraft
 * server.
 */
@Timeout(60)
final class TurnObserverTest {
    /** Each worker on a made-up node of its own, and really wherever the system puts it. */
    private record SeparateNodes(int workerCount) implements WorkerPlacement {
        @Override
        public int node(int worker) {
            return worker;
        }

        @Override
        public void enter(int worker) {
        }
    }

    private static void runTurn(TurnPool pool, TurnPriority priority) {
        runTurn(pool, priority, 0);
    }

    private static void runTurn(TurnPool pool, TurnPriority priority, int home) {
        CountDownLatch began = new CountDownLatch(1);
        TurnHandle owner = Objects.requireNonNull(pool.admit(priority, home, (_, _) -> began.countDown()));
        owner.signal();
        await(began, "the owner got no turn");
    }

    /** The turn of the session came before, so it is none of the measured time's. */
    @Test
    void reportsOnlyTheWaitsOfTheMeasuredTime() {
        try (TurnPool pool = new TurnPool(1, 64, 1, (_, _) -> {
        })) {
            runTurn(pool, TurnPriority.SESSION);
            PoolUsage before = pool.usage();
            runTurn(pool, TurnPriority.PLAYER);

            JsonObject waits = TurnObserver.reportWaits(pool.usage().since(before));
            assertEquals(Set.of("session", "player", "ordinary", "background"), waits.keySet());

            JsonObject none = new JsonObject();
            none.addProperty("turnsBegun", 0L);
            assertEquals(none, waits.getAsJsonObject("session"));

            JsonObject player = waits.getAsJsonObject("player");
            assertEquals(1, player.get("turnsBegun").getAsLong());
            assertEquals(0.0, player.get("awayShare").getAsDouble(), "the only worker is every owner's home");
            double longest = player.get("maxMs").getAsDouble();
            assertTrue(longest >= 0);
            for (String quantile : Set.of("p50Ms", "p95Ms", "p99Ms")) {
                assertEquals(longest, player.get(quantile).getAsDouble(), "there is only one wait");
            }
        }
    }

    /** One worker is held, so the other one, on another node, runs all turns of its owners. */
    @Test
    void reportsOnlyTheRemoteTurnsOfTheMeasuredTime() {
        try (TurnPool pool = TurnPool.placed(new SeparateNodes(2), 128, 1, (_, _) -> {
        })) {
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger heldWorker = new AtomicInteger();
            try {
                Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, 0, (_, worker) -> {
                    heldWorker.set(worker);
                    held.countDown();
                    await(release, "the worker was not released");
                })).signal();
                await(held, "no worker is held");

                runTurn(pool, TurnPriority.PLAYER, heldWorker.get());
                Map<TurnPriority, Long> before = Objects.requireNonNull(TurnObserver.remoteTurns(pool));
                runTurn(pool, TurnPriority.PLAYER, heldWorker.get());
                runTurn(pool, TurnPriority.PLAYER, heldWorker.get());
                runTurn(pool, TurnPriority.SESSION, 1 - heldWorker.get());
                Map<TurnPriority, Long> after = Objects.requireNonNull(TurnObserver.remoteTurns(pool));

                JsonObject expected = new JsonObject();
                expected.addProperty("session", 0L);
                expected.addProperty("player", 2L);
                expected.addProperty("ordinary", 0L);
                expected.addProperty("background", 0L);
                assertEquals(expected, TurnObserver.reportRemoteTurns(before, after));
            } finally {
                // The pool's close waits for the turn.
                release.countDown();
            }
        }
    }

    @Test
    void withoutPlacesThereAreNoRemoteTurnsToReport() {
        try (TurnPool pool = new TurnPool(1, 64, 1, (_, _) -> {
        })) {
            assertNull(TurnObserver.remoteTurns(pool));
        }
    }
}
