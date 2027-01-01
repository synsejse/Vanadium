package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.world.entity.MobCategory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Counts of two levels on two workers. The test's thread is the host. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class CountTurnTest {
    private static final int WORKERS = 2;
    private static final MobCategory ANIMAL = MobCategory.CREATURE;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final CountedMobs mobs = new CountedMobs();
    private final CountTurn count = new CountTurn("one");
    private final AtomicInteger turns = new AtomicInteger();
    private final TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0,
            (owner, worker) -> {
                this.turns.incrementAndGet();
                this.count.run(owner, worker);
            }));

    /** Lets a count go that a test holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get(), "a turn failed");
    }

    @Test
    void laterCountKeepsTheChunksThatDidNotChange() {
        SpawnWorld.addPack(this.mobs, ANIMAL, 4, 0, 0);
        SpawnMember walker = SpawnWorld.mob(ANIMAL, 1, 0);
        this.mobs.count(walker);
        assertEquals(5, this.countNear(SpawnWorld.playersIn(0, 0)).caps().count(0, ANIMAL));

        this.mobs.uncount(walker);
        assertEquals(4, this.countNear(SpawnWorld.playersIn(0, 0)).caps().count(0, ANIMAL));
        // Only the player moves.
        assertEquals(0, this.countNear(SpawnWorld.playersIn(100, 0)).caps().count(0, ANIMAL));
        assertEquals(4, this.countNear(SpawnWorld.playersIn(-3, 0)).caps().count(0, ANIMAL));
    }

    @Test
    void largeCountTakesSeveralTurns() {
        int width = 50;
        for (int x = 0; x < width; x++) {
            for (int z = 0; z < width; z++) {
                this.mobs.count(SpawnWorld.mob(ANIMAL, x, z));
            }
        }
        int[] places = new int[200];
        SpawnCensus census = this.countNear(SpawnWorld.playersIn(places));
        int near = census.caps().count(0, ANIMAL);
        assertTrue(near > 0);
        for (int player = 1; player < places.length / 2; player++) {
            assertEquals(near, census.caps().count(player, ANIMAL));
        }
        assertTrue(this.turns.get() > 2, "one turn did the whole count");
    }

    @Test
    void chargesAreOnlyAddedUpWhenTheyChange() {
        SpawnMember charged = SpawnWorld.mob(MobCategory.MONSTER, 0, 0);
        this.mobs.count(charged);
        this.mobs.setCharge(charged, new MobCharge(0, 64, 0, 1));
        ChargeField field = this.countNear(SpawnWorld.playersIn(0, 0)).charges();
        assertEquals(0.5, field.potentialAt(2, 64, 0));

        SpawnWorld.addPack(this.mobs, ANIMAL, 1, 0, 0);
        assertSame(field, this.countNear(SpawnWorld.playersIn(0, 0)).charges());
        this.mobs.uncount(charged);
        assertEquals(0, this.countNear(SpawnWorld.playersIn(0, 0)).charges().potentialAt(2, 64, 0));
    }

    /** The old census stays, and another level gets its own meanwhile. */
    @Test
    void heldCountHoldsUpNoOther() {
        SpawnCensus first = this.countNear(SpawnWorld.playersIn(0, 0));
        CountDownLatch held = new CountDownLatch(1);
        this.count.setGate(() -> {
            held.countDown();
            Threads.await(this.release);
        });
        SpawnWorld.addPack(this.mobs, ANIMAL, 2, 0, 0);
        CountRequest request = this.mobs.capture(SpawnWorld.playersIn(0, 0));
        this.request(this.count, this.handle, request);
        Threads.await(held);

        CountedMobs otherMobs = new CountedMobs();
        CountTurn other = new CountTurn("other");
        TurnHandle otherHandle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, other));
        SpawnWorld.addPack(otherMobs, ANIMAL, 3, 0, 0);
        this.request(other, otherHandle, otherMobs.capture(SpawnWorld.playersIn(0, 0)));
        assertEquals(3, this.await(other, 1).caps().count(0, ANIMAL));
        assertSame(first, this.count.census());

        this.release.countDown();
        assertEquals(2, this.await(this.count, request.revision()).caps().count(0, ANIMAL));
    }

    @Test
    void secondRequestHasToWaitForTheFirst() {
        CountTurn idle = new CountTurn("idle");
        idle.request(this.mobs.capture(SpawnWorld.playersIn()));
        CountRequest second = this.mobs.capture(SpawnWorld.playersIn());
        assertThrows(IllegalStateException.class, () -> idle.request(second));
    }

    /** As when a level closes with a count on its way. */
    @Test
    void retiredCountIsNotSignalled() {
        this.handle.retire();
        this.count.request(this.mobs.capture(SpawnWorld.playersIn(0, 0)));
        assertFalse(this.handle.signal());
        assertNull(this.count.census());
    }

    private SpawnCensus countNear(PlayerSpots players) {
        CountRequest request = this.mobs.capture(players);
        this.request(this.count, this.handle, request);
        return this.await(this.count, request.revision());
    }

    private void request(CountTurn count, TurnHandle handle, CountRequest request) {
        count.request(request);
        assertTrue(handle.signal());
    }

    private SpawnCensus await(CountTurn count, long revision) {
        Threads.await(() -> this.failure.get() != null
                || count.census() != null && count.census().revision() == revision, "the count did not end");
        assertNull(this.failure.get(), "a turn failed");
        return Objects.requireNonNull(count.census());
    }
}
