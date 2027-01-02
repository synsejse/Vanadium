package com.synsenetwork.vanadium.orb;

import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.DropTerrain;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real turns on a real pool. This thread is the server's. */
@Timeout(60)
final class OrbTurnTest {
    private static final int WORKERS = 2;
    private static final long SLOT_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final Vec3 IN_THE_AIR = DropTerrain.LYING.add(0.0, 3.0, 0.0);
    private static final UUID ORB = new UUID(1, 1);
    private static final UUID OTHER_ORB = new UUID(1, 2);
    private static final UUID PLAYER = new UUID(2, 1);

    /** Holds the turns of one orb until it is opened. */
    private static final class Hold implements OrbGate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void drafted(UUID orb, Vec3 published, Vec3 planned) {
            if (orb.equals(ORB)) {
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
    private final OrbSimulation simulation = new OrbSimulation(this.publications, WORKERS, this.clock, _ -> true,
            (_, _) -> this.terrain, DropTerrain.BLOCKS);
    private final PublishedOrbs orbs = new PublishedOrbs(this.publications, this.publications.publisher(WORKERS), 0);
    private final Hold hold = new Hold();

    @AfterEach
    void closePool() {
        // The close waits for a held turn, also when a check has failed.
        this.hold.released.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    /** The neighbour has the same home, which is stuck. Nobody signals it when the player comes. */
    @Test
    void anOrbFliesToAPlayerWhileAnothersTurnIsHeld() {
        this.simulation.setGate(this.hold);
        OrbTurn held = this.create(ORB, IN_THE_AIR, 0);
        OrbTurn neighbour = this.create(OTHER_ORB, DropTerrain.LYING, 0);
        OrbState before = state(held);
        int home = this.admit(held, 0).home();
        await(this.hold.entered, "the turn did not come");
        assertEquals(home, this.admit(neighbour, home).home());
        await(() -> state(neighbour).resting(), "the other orb does not come to rest");

        Vec3 player = DropTerrain.LYING.add(3.0, 0.0, 0.0);
        this.simulation.setTargets(new OrbTargets(List.of(OrbTargetsTest.player(PLAYER, player, true))));
        await(() -> state(neighbour).pose().position().distanceTo(player) < 1.5, "the other orb does not come");
        assertEquals(PLAYER, state(neighbour).followed());
        assertEquals(before, state(held));

        this.hold.released.countDown();
        await(() -> state(held).age() > before.age(), "the orb that was held does not go on");
    }

    /** The server thread ended the old turns after a push, and the orb got others where it is by then. */
    @Test
    void anOldTurnDoesNotOverwriteALaterLife() {
        this.simulation.setGate(this.hold);
        OrbTurn old = this.create(ORB, IN_THE_AIR, 0);
        TurnHandle handle = this.admit(old, 0);
        await(this.hold.entered, "the turn did not come");

        handle.retire();
        this.orbs.retire(old);
        assertNull(old.state());
        OrbTurn later = this.create(ORB, DropTerrain.LYING.add(3.0, 0.0, 3.0), 100);
        OrbState before = state(later);
        this.orbs.retire(old);
        assertEquals(before, state(later), "retiring the old life again has touched the later one");

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the old turn did not end");
        assertEquals(before, state(later));
        assertNull(old.state());
        assertFalse(handle.signal());
    }

    /** Collected, merged into another or gone with its chunk. */
    @Test
    void aTurnUnderWayDoesNotBringARetiredOrbBack() {
        this.simulation.setGate(this.hold);
        OrbTurn orb = this.create(ORB, IN_THE_AIR, 0);
        TurnHandle handle = this.admit(orb, 0);
        await(this.hold.entered, "the turn did not come");
        handle.retire();
        this.orbs.retire(orb);

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the turn did not end");
        assertNull(orb.state());
        assertNull(this.publications.slots().find(0, OrbState.KIND, ORB.getMostSignificantBits(),
                ORB.getLeastSignificantBits()), "the orb has left something behind");
    }

    @Test
    void anOrbHasOneLifeAtATime() {
        OrbTurn first = this.create(ORB, IN_THE_AIR, 0);
        assertNull(this.tryCreate(ORB, DropTerrain.LYING, 0));
        assertEquals(IN_THE_AIR, state(first).pose().position());

        this.orbs.retire(first);
        this.create(ORB, DropTerrain.LYING, 0);
    }

    /** In this thread, which no worker's turn meets here: a frozen clock sets no timer. */
    @Test
    void anOrbHasOneTurnPerSlotAndNoneWhileTheGameIsFrozen() {
        await(() -> this.clock.slot() > 1, "the clock stands still");
        this.clock.freeze();
        OrbTurn orb = this.create(ORB, IN_THE_AIR, 0);
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, orb));
        orb.run(handle, 0);
        OrbState first = state(orb);
        assertEquals(this.clock.slot(), first.lastTurn());
        assertNotEquals(IN_THE_AIR, first.pose().position());

        orb.run(handle, 0);
        assertEquals(first, state(orb));
    }

    @Test
    void aStoppedPolicyKeepsTurnsFromAdvancing() {
        OrbSimulation stopped = new OrbSimulation(this.publications, WORKERS, this.clock, _ -> false,
                (_, _) -> this.terrain, DropTerrain.BLOCKS);
        OrbState start = OrbScene.orb(IN_THE_AIR, Vec3.ZERO, false, 0);
        OrbTurn orb = Objects.requireNonNull(
                this.orbs.create(stopped, ORB, start, OrbScene.rangeAround(IN_THE_AIR)));
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, orb));
        orb.run(handle, 0);

        assertEquals(start, state(orb));
    }

    /** It stops at the edge, and goes on once the server thread has seen that the way is free. */
    @Test
    void anOrbGoesOnWhenItsRangeGrows() {
        DropRange narrow = new DropRange(OrbScene.SIZE.box(IN_THE_AIR).inflate(0.5));
        OrbTurn orb = Objects.requireNonNull(this.orbs.create(this.simulation, ORB,
                OrbScene.orb(IN_THE_AIR, Vec3.ZERO, false, 0), narrow));
        this.admit(orb, 0);
        await(() -> state(orb).age() > 2, "the orb has no turns");
        long slot = this.clock.slot();
        await(() -> this.clock.slot() > slot + 20, "the clock stands still");
        assertTrue(narrow.covers(OrbScene.SIZE.box(state(orb).pose().position())));

        orb.setRange(OrbScene.rangeAround(IN_THE_AIR));
        await(() -> state(orb).pose().onGround(), "the orb did not go on");
    }

    @Test
    void anOrbStopsWhereVanillaHasToGoOn() {
        this.terrain.place(BlockPos.containing(DropTerrain.LYING), Blocks.WATER.defaultBlockState());
        OrbTurn orb = this.create(ORB, IN_THE_AIR, 0);
        TurnHandle handle = this.admit(orb, 0);

        await(() -> state(orb).handedBack(), "the orb is not handed back");
        OrbState last = state(orb);
        assertTrue(last.pose().position().y >= DropTerrain.LYING.y + 1.0, "the orb is in the water");
        handle.signal();
        long slot = this.clock.slot();
        await(() -> this.clock.slot() > slot + 5 && this.pool.runningTurns().isEmpty(), "a turn did not end");
        assertEquals(last, state(orb));
    }

    private OrbTurn create(UUID orb, Vec3 position, int age) {
        return Objects.requireNonNull(this.tryCreate(orb, position, age), "the orb was refused");
    }

    private @Nullable OrbTurn tryCreate(UUID orb, Vec3 position, int age) {
        return this.orbs.create(this.simulation, orb, OrbScene.orb(position, Vec3.ZERO, false, age),
                OrbScene.rangeAround(position));
    }

    private TurnHandle admit(OrbTurn orb, int home) {
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, home, orb));
        assertTrue(handle.signal());
        return handle;
    }

    private static OrbState state(OrbTurn orb) {
        return Objects.requireNonNull(orb.state());
    }
}
