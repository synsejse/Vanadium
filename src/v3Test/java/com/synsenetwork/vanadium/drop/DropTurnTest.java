package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real turns on a real pool. This thread is the server's. */
@Timeout(60)
final class DropTurnTest {
    private static final int WORKERS = 2;
    private static final long SLOT_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final DropTimers TIMERS = new DropTimers(0, 10);
    private static final Vec3 IN_THE_AIR = DropTerrain.LYING.add(0.0, 3.0, 0.0);
    private static final UUID DROP = new UUID(1, 1);
    private static final UUID OTHER_DROP = new UUID(1, 2);

    /** Holds the turns of one item until it is opened. */
    private static final class Hold implements DropGate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void drafted(UUID drop, Vec3 published, Vec3 planned) {
            if (drop.equals(DROP)) {
                this.entered.countDown();
                await(this.released, "the turn was not released");
            }
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 64);
    private final DropTerrain terrain = DropTerrain.stone();
    private final TurnClock clock = new TurnClock(1, SLOT_NANOS);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final DropSimulation simulation = new DropSimulation(this.publications, WORKERS, this.clock, _ -> true,
            (_, _) -> this.terrain, DropTerrain.BLOCKS);
    private final PublishedDrops drops = new PublishedDrops(this.publications, this.publications.publisher(WORKERS),
            0);
    private final Hold hold = new Hold();

    @AfterEach
    void closePool() {
        // The close waits for a held turn, also when a check has failed.
        this.hold.released.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    @Test
    void anItemFallsAndGetsOlderWithoutAnybodysSignal() {
        DropTurn drop = this.create(DROP, IN_THE_AIR, TIMERS);
        this.admit(drop, 0);

        await(() -> state(drop).pose().onGround(), "the item did not land");
        assertEquals(DropTerrain.LYING.y, state(drop).pose().position().y, 1.0E-9);
        awaitTurns(drop, 10);
        DropState now = state(drop);
        assertEquals(now.ticks(), now.timers().age(), "a turn has moved the item without its age, or the reverse");
        assertEquals(0, now.timers().pickupDelay());
    }

    /** The neighbour has the same home, which is stuck. */
    @Test
    void aHeldTurnHoldsUpNobodyElseAndIsNotSeen() {
        this.simulation.setGate(this.hold);
        DropTurn held = this.create(DROP, IN_THE_AIR, TIMERS);
        DropTurn neighbour = this.create(OTHER_DROP, IN_THE_AIR, TIMERS);
        DropState before = state(held);
        int home = this.admit(held, 0).home();
        await(this.hold.entered, "the turn did not come");

        assertEquals(home, this.admit(neighbour, home).home());
        await(() -> state(neighbour).pose().onGround(), "the other item did not land");
        assertEquals(before, state(held));

        this.hold.released.countDown();
        await(() -> state(held).pose().onGround(), "the item that was held did not land");
    }

    /** The server thread ended the old turns after a kick, and the item got others where it is by then. */
    @Test
    void anOldTurnDoesNotOverwriteALaterLife() {
        this.simulation.setGate(this.hold);
        DropTurn old = this.create(DROP, IN_THE_AIR, TIMERS);
        TurnHandle handle = this.admit(old, 0);
        await(this.hold.entered, "the turn did not come");

        handle.retire();
        this.drops.retire(old);
        assertNull(old.state());
        DropTurn later = this.create(DROP, DropTerrain.LYING.add(3.0, 0.0, 3.0), new DropTimers(100, 0));
        DropState before = state(later);
        this.drops.retire(old);
        assertEquals(before, state(later), "retiring the old life again has touched the later one");

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the old turn did not end");
        assertEquals(before, state(later));
        assertNull(old.state());
        assertFalse(handle.signal());
    }

    /** As {@link DropTurns#reloadMaterials} does it. */
    @Test
    void anOldTurnDoesNotOutliveAReload() {
        this.simulation.setGate(this.hold);
        DropTurn old = this.create(DROP, DropTerrain.LYING, TIMERS);
        TurnHandle handle = this.admit(old, 0);
        await(this.hold.entered, "the turn did not come");

        try (TaggedBlock _ = new TaggedBlock(Blocks.STONE, BlockTags.FALL_DAMAGE_RESETTING)) {
            this.simulation.setBlocks(DropBlocks.ofRegisteredBlocks());
        }
        handle.retire();
        this.drops.retire(old);
        DropTurn later = this.create(DROP, DropTerrain.LYING, TIMERS);
        DropState before = state(later);

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the old turn did not end");
        assertNull(old.state());
        assertEquals(before, state(later), "the old turn has published what it found out with the old tags");

        this.admit(later, 0);
        await(() -> state(later).handedBack(), "a later turn does not know the new tags");
        assertNull(state(later).evidence());
    }

    /** Picked up, or gone with its chunk. */
    @Test
    void aTurnUnderWayDoesNotBringARetiredItemBack() {
        this.simulation.setGate(this.hold);
        DropTurn drop = this.create(DROP, IN_THE_AIR, TIMERS);
        TurnHandle handle = this.admit(drop, 0);
        await(this.hold.entered, "the turn did not come");
        handle.retire();
        this.drops.retire(drop);

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the turn did not end");
        assertNull(drop.state());
        assertNull(this.publications.slots().find(0, DropState.KIND, DROP.getMostSignificantBits(),
                DROP.getLeastSignificantBits()), "the item has left something behind");
        assertNull(this.publications.slots().find(0, DropRange.KIND, DROP.getMostSignificantBits(),
                DROP.getLeastSignificantBits()), "the item has left its range behind");
    }

    @Test
    void anItemHasOneLifeAtATime() {
        DropTurn first = this.create(DROP, IN_THE_AIR, TIMERS);
        assertNull(this.tryCreate(DROP, DropTerrain.LYING, TIMERS));
        assertEquals(IN_THE_AIR, state(first).pose().position());

        this.drops.retire(first);
        assertNotNull(this.tryCreate(DROP, DropTerrain.LYING, TIMERS));
    }

    /** In this thread, which no worker's turn meets here: a frozen clock sets no timer. */
    @Test
    void anItemHasOneTurnPerSlot() {
        await(() -> this.clock.slot() > 1, "the clock stands still");
        this.clock.freeze();
        DropTurn drop = this.create(DROP, IN_THE_AIR, TIMERS);
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, drop));
        drop.run(handle, 0);
        DropState first = state(drop);
        assertEquals(this.clock.slot(), first.lastTurn());
        assertNotEquals(IN_THE_AIR, first.pose().position());

        drop.run(handle, 0);
        assertEquals(first, state(drop));
    }

    @Test
    void aStoppedPolicyKeepsTurnsFromAdvancing() {
        DropSimulation stopped = new DropSimulation(this.publications, WORKERS, this.clock, _ -> false,
                (_, _) -> this.terrain, DropTerrain.BLOCKS);
        DropState start = DropTerrain.drop(IN_THE_AIR, Vec3.ZERO, false, TIMERS);
        DropTurn drop = Objects.requireNonNull(
                this.drops.create(stopped, DROP, start, DropTerrain.rangeAround(IN_THE_AIR)));
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, drop));
        drop.run(handle, 0);

        assertEquals(start, state(drop));
    }

    /** It stops at the edge, and goes on once the server thread has seen that the way is free. */
    @Test
    void anItemGoesOnWhenItsRangeGrows() {
        DropState start = DropTerrain.drop(IN_THE_AIR, Vec3.ZERO, false, TIMERS);
        DropRange narrow = new DropRange(DropTerrain.SIZE.box(IN_THE_AIR).inflate(0.5));
        DropTurn drop = Objects.requireNonNull(this.drops.create(this.simulation, DROP, start, narrow));
        this.admit(drop, 0);
        awaitTurns(drop, 2);
        long slot = this.clock.slot();
        await(() -> this.clock.slot() > slot + 20, "the clock stands still");
        assertTrue(narrow.covers(DropTerrain.SIZE.box(state(drop).pose().position())));

        assertTrue(this.drops.tell(drop, DropTerrain.rangeAround(IN_THE_AIR)));
        await(() -> state(drop).pose().onGround(), "the item did not go on");
    }

    @Test
    void anItemStopsWhereVanillaHasToGoOn() {
        this.terrain.place(BlockPos.containing(DropTerrain.LYING), Blocks.WATER.defaultBlockState());
        DropTurn drop = this.create(DROP, IN_THE_AIR, TIMERS);
        TurnHandle handle = this.admit(drop, 0);

        await(() -> state(drop).handedBack(), "the item is not handed back");
        DropState last = state(drop);
        assertTrue(last.pose().position().y >= DropTerrain.LYING.y + 1.0, "the item is in the water");
        handle.signal();
        long slot = this.clock.slot();
        await(() -> this.clock.slot() > slot + 5 && this.pool.runningTurns().isEmpty(), "a turn did not end");
        assertEquals(last, state(drop));
    }

    @Test
    void anItemWhoseTimeIsOverStops() {
        DropTurn drop = this.create(DROP, DropTerrain.LYING, new DropTimers(DropTimers.LIFETIME - 3, 0));
        TurnHandle handle = this.admit(drop, 0);

        await(() -> state(drop).isOver(), "the item does not get old");
        handle.signal();
        long slot = this.clock.slot();
        await(() -> this.clock.slot() > slot + 5 && this.pool.runningTurns().isEmpty(), "a turn did not end");
        assertEquals(DropTimers.LIFETIME, state(drop).timers().age());
    }

    private DropTurn create(UUID drop, Vec3 position, DropTimers timers) {
        return Objects.requireNonNull(this.tryCreate(drop, position, timers), "the item was refused");
    }

    private @Nullable DropTurn tryCreate(UUID drop, Vec3 position, DropTimers timers) {
        return this.drops.create(this.simulation, drop, DropTerrain.drop(position, Vec3.ZERO, false, timers),
                DropTerrain.rangeAround(position));
    }

    private TurnHandle admit(DropTurn drop, int home) {
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, home, drop));
        assertTrue(handle.signal());
        return handle;
    }

    private static DropState state(DropTurn drop) {
        return Objects.requireNonNull(drop.state());
    }

    /** Waits for so many more turns, as far as they can be told apart from here. */
    private static void awaitTurns(DropTurn drop, int turns) {
        for (int i = 0; i < turns; i++) {
            long last = state(drop).lastTurn();
            await(() -> state(drop).lastTurn() > last, "the item has no more turns");
        }
    }
}
