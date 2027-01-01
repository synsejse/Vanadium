package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.turn.PoolUsage;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the result says of the waits for a worker, from a pool without a Minecraft server. */
@Timeout(60)
final class TurnObserverTest {
    private static void runTurn(TurnPool pool, TurnPriority priority) {
        CountDownLatch began = new CountDownLatch(1);
        TurnHandle owner = Objects.requireNonNull(pool.admit(priority, 0, (_, _) -> began.countDown()));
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
}
