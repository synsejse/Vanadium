package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.hubbench.MobStalls.Progress;
import com.synsenetwork.vanadium.hubbench.MobStalls.Stall;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Threads.await;
import static com.synsenetwork.vanadium.live.Threads.join;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Threads of the test's own in place of workers. This thread is the server's. */
@Timeout(60)
final class MobStallsTest {
    /** Longer than any test takes. */
    private static final int LONG_MILLIS = 120_000;
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final Vec3 MOVED = new Vec3(0.1, 0, 0);

    private final UUID first = new UUID(0, 1);
    private final UUID second = new UUID(0, 2);
    private final Map<UUID, HubMob> mobs = Map.of(this.first, new HubMob(11), this.second, new HubMob(12));
    private final List<MobStalls> created = new ArrayList<>();

    private MobStalls create(int stallMillis, int everyMillis) {
        MobStalls stalls = new MobStalls(this.mobs, stallMillis, everyMillis, () -> new Progress(0, 0, 0));
        this.created.add(stalls);
        return stalls;
    }

    @AfterEach
    void release() {
        this.created.forEach(MobStalls::release);
    }

    private static Thread turn(MobStalls stalls, UUID mob) {
        return Thread.ofPlatform().daemon().start(() -> {
            stalls.drafted(mob, Vec3.ZERO, MOVED);
            stalls.published(mob);
        });
    }

    private int turns(UUID mob) {
        return Objects.requireNonNull(this.mobs.get(mob)).turns.get();
    }

    @Test
    void holdsOneTurnWhileOthersPass() {
        MobStalls stalls = this.create(LONG_MILLIS, 1);
        stalls.drafted(this.first, Vec3.ZERO, MOVED);
        assertNull(stalls.current(), "a turn was held before the beginning");
        stalls.published(this.first);

        stalls.begin();
        Thread held = turn(stalls, this.first);
        await(() -> stalls.current() != null, "no turn was held");
        Stall stall = Objects.requireNonNull(stalls.current());
        join(turn(stalls, this.second), LIMIT);

        assertEquals(11, stall.entity);
        assertFalse(stall.isOver());
        assertEquals(1, this.turns(this.first), "the unfinished move counts");
        assertEquals(1, this.turns(this.second));

        stalls.stop();
        assertFalse(stalls.isStopped(), "the held turn was forgotten");
        stalls.release();
        join(held, LIMIT);
        assertEquals(2, this.turns(this.first));
        assertTrue(stall.isOver());
        assertTrue(stalls.isStopped());
        assertEquals(0, stalls.count(), "a stall that was cut short counts");
    }

    @Test
    void holdsTurnsAgainAndAgain() {
        MobStalls stalls = this.create(1, 1);
        stalls.begin();
        await(() -> {
            stalls.drafted(this.first, Vec3.ZERO, MOVED);
            return stalls.count() == 3;
        }, "turns were not held again");

        stalls.stop();
        assertTrue(stalls.isStopped());
        stalls.drafted(this.first, Vec3.ZERO, MOVED);

        JsonObject report = stalls.report();
        assertEquals(3, report.getAsJsonObject("duration").get("count").getAsInt());
        assertEquals(3, report.get("withPlannedMove").getAsInt());
    }

    @Test
    void theControlHoldsNone() {
        MobStalls stalls = this.create(0, 1);
        stalls.begin();
        stalls.drafted(this.first, Vec3.ZERO, MOVED);

        assertNull(stalls.current());
        assertEquals(0, this.turns(this.first));
        stalls.published(this.first);
        assertEquals(1, this.turns(this.first));
        stalls.stop();
        assertTrue(stalls.isStopped());
    }

    @Test
    void holdsNoTurnOfAnUnknownMob() {
        MobStalls stalls = this.create(LONG_MILLIS, 1);
        stalls.begin();

        join(Thread.ofPlatform().daemon().start(() -> stalls.drafted(new UUID(0, 3), Vec3.ZERO, MOVED)), LIMIT);
        assertEquals(1, stalls.workers().size());
    }
}
