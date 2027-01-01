package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real turns on a real pool. This thread is the server's. */
@Timeout(60)
final class VehicleTurnTest {
    private static final int WORKERS = 2;
    private static final long SLOT_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final Vec3 PUSH = new Vec3(0.3, 0.0, 0.0);
    private static final UUID BOAT = new UUID(1, 1);
    private static final UUID OTHER_BOAT = new UUID(1, 2);

    /** Holds the turns of one boat until it is opened. */
    private static final class Hold implements VehicleGate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void drafted(UUID boat, Vec3 published, Vec3 planned) {
            if (boat.equals(BOAT)) {
                this.entered.countDown();
                await(this.released, "the turn was not released");
            }
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 64);
    private final PondTerrain terrain = PondTerrain.pond();
    private final TurnClock clock = new TurnClock(1, SLOT_NANOS);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final VehicleSimulation simulation = new VehicleSimulation(this.publications, WORKERS, this.clock,
            _ -> true, (_, _) -> this.terrain, PondTerrain.BLOCKS);
    private final PublishedVehicles vehicles = new PublishedVehicles(this.publications,
            this.publications.publisher(WORKERS), 0);
    private final Hold hold = new Hold();

    @AfterEach
    void closePool() {
        // The close waits for a held turn, also when a check has failed.
        this.hold.released.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    @Test
    void aBoatAdvancesWithoutAnybodysSignal() {
        VehicleTurn boat = this.create(BOAT, PondTerrain.COW);
        this.admit(boat, 0);

        awaitTurns(boat, 20);
    }

    /** The neighbour has the same home, which is stuck. */
    @Test
    void aHeldTurnHoldsUpNobodyElseAndIsNotSeen() {
        this.simulation.setGate(this.hold);
        VehicleTurn held = this.create(BOAT, PondTerrain.COW);
        VehicleTurn neighbour = this.create(OTHER_BOAT, PondTerrain.PIG);
        VehicleTree before = tree(held);
        assertTrue(this.vehicles.tell(held, PondTerrain.input(PUSH)));
        int home = this.admit(held, 0).home();
        await(this.hold.entered, "the turn did not come");

        assertEquals(home, this.admit(neighbour, home).home());
        awaitTurns(neighbour, 20);
        assertEquals(before, tree(held));

        this.hold.released.countDown();
        awaitTurns(held, 2);
        assertTrue(tree(held).pose().position().x > PondTerrain.AFLOAT.x + 0.2);
    }

    @Test
    void aTurnUnderWayDoesNotOverwriteATeleport() {
        this.simulation.setGate(this.hold);
        VehicleTurn boat = this.create(BOAT, PondTerrain.COW);
        assertTrue(this.vehicles.tell(boat, PondTerrain.input(PUSH)));
        this.admit(boat, 0);
        await(this.hold.entered, "the turn did not come");

        Vec3 elsewhere = PondTerrain.AFLOAT.add(-4.0, 0.0, 3.0);
        assertTrue(this.vehicles.move(boat, poseAt(elsewhere), PUSH));
        this.hold.released.countDown();

        awaitTurns(boat, 5);
        assertEquals(elsewhere.x, tree(boat).pose().position().x, 1.0E-9);
        assertEquals(elsewhere.z, tree(boat).pose().position().z, 1.0E-9);
        assertEquals(elsewhere.x, tree(boat).seats().getFirst().position().x, 1.0E-9);
    }

    /** One rider gets off while the boat's turn with both is under way. */
    @Test
    void anOldTurnDoesNotBringARiderBack() {
        this.simulation.setGate(this.hold);
        VehicleTurn old = this.create(BOAT, PondTerrain.COW, PondTerrain.PIG);
        TurnHandle handle = this.admit(old, 0);
        await(this.hold.entered, "the turn did not come");

        handle.retire();
        this.vehicles.retire(old);
        assertNull(old.tree());
        VehicleTurn later = this.create(BOAT, PondTerrain.COW);
        VehicleTurn other = this.create(OTHER_BOAT, PondTerrain.PIG);
        VehicleTree before = tree(later);
        this.vehicles.retire(old);
        assertEquals(before, tree(later));

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the old turn did not end");
        assertEquals(before, tree(later));
        assertEquals(List.of(PondTerrain.PIG), tree(other).riders());
        assertNull(old.tree());
        assertFalse(handle.signal());
    }

    @Test
    void aRiderIsInOneBoat() {
        VehicleTurn boat = this.create(BOAT, PondTerrain.COW, PondTerrain.PIG);
        assertNull(this.tryCreate(OTHER_BOAT, PondTerrain.PIG));
        assertNull(this.publications.slots().find(0, VehicleTree.KIND, OTHER_BOAT.getMostSignificantBits(),
                OTHER_BOAT.getLeastSignificantBits()), "a refused boat leaves something behind");
        assertEquals(new RiderClaim(BOAT), this.claimOn(PondTerrain.PIG));

        this.vehicles.retire(boat);
        assertNull(this.claimOn(PondTerrain.PIG));
        assertNotNull(this.tryCreate(OTHER_BOAT, PondTerrain.PIG));
        assertEquals(new RiderClaim(OTHER_BOAT), this.claimOn(PondTerrain.PIG));
        assertNull(this.claimOn(PondTerrain.COW));
    }

    /** In this thread, which no worker's turn meets here: a frozen clock sets no timer. */
    @Test
    void aTeleportGivesNoSecondTurnInTheSameSlot() {
        await(() -> this.clock.slot() > 1, "the clock stands still");
        this.clock.freeze();
        VehicleTurn boat = this.create(BOAT, PondTerrain.COW);
        assertTrue(this.vehicles.tell(boat, PondTerrain.input(PUSH)));
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, boat));
        boat.run(handle, 0);
        VehicleTree first = tree(boat);
        assertEquals(this.clock.slot(), first.lastTurn());
        assertNotEquals(PondTerrain.AFLOAT, first.pose().position());

        boat.run(handle, 0);
        assertEquals(first, tree(boat));
        assertTrue(this.vehicles.move(boat, poseAt(PondTerrain.AFLOAT), PUSH));
        boat.run(handle, 0);
        assertEquals(PondTerrain.AFLOAT, tree(boat).pose().position());
    }

    @Test
    void aStoppedPolicyKeepsTurnsFromAdvancing() {
        VehicleSimulation stopped = new VehicleSimulation(this.publications, WORKERS, this.clock, _ -> false,
                (_, _) -> this.terrain, PondTerrain.BLOCKS);
        VehicleTree start = PondTerrain.afloat(PondTerrain.COW);
        VehicleTurn boat = Objects.requireNonNull(this.vehicles.create(stopped, BOAT, start,
                PondTerrain.input(PUSH), new EntityMotion(), 1));
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, boat));
        boat.run(handle, 0);

        assertEquals(start, tree(boat));
    }

    private static BoatPose poseAt(Vec3 position) {
        BoatPose afloat = PondTerrain.afloat(PondTerrain.COW).pose();
        return new BoatPose(position, Vec3.ZERO, afloat.yRot(), afloat.xRot(), false, false, 0.0, afloat.status(),
                0.0);
    }

    private @Nullable RiderClaim claimOn(Rider rider) {
        return this.publications.slots().slot(new SlotKey<>(0, RiderClaim.KIND, rider.uuid().getMostSignificantBits(),
                rider.uuid().getLeastSignificantBits())).observe().value();
    }

    private VehicleTurn create(UUID boat, Rider... riders) {
        return Objects.requireNonNull(this.tryCreate(boat, riders), "the boat was refused");
    }

    private @Nullable VehicleTurn tryCreate(UUID boat, Rider... riders) {
        return this.vehicles.create(this.simulation, boat, PondTerrain.afloat(riders), PondTerrain.input(Vec3.ZERO),
                new EntityMotion(), 1);
    }

    private TurnHandle admit(VehicleTurn boat, int home) {
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, home, boat));
        assertTrue(handle.signal());
        return handle;
    }

    private static VehicleTree tree(VehicleTurn boat) {
        return Objects.requireNonNull(boat.tree());
    }

    /** Waits for so many more turns, as far as they can be told apart from here. */
    private static void awaitTurns(VehicleTurn boat, int turns) {
        for (int i = 0; i < turns; i++) {
            long last = tree(boat).lastTurn();
            await(() -> tree(boat).lastTurn() > last, "the boat has no more turns");
        }
    }
}
