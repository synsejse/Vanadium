package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Publications;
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

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real turns on a real pool. This thread is the server's. */
@Timeout(60)
final class MobTurnTest {
    private static final int WORKERS = 2;
    private static final long SLOT_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final Vec3 PUSH = new Vec3(0.3, 0.0, 0.0);

    /** Holds the turns of one mob until it is opened. */
    private static final class Hold implements TurnGate {
        private final UUID mob;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);

        private Hold(UUID mob) {
            this.mob = mob;
        }

        @Override
        public void drafted(UUID mob, Vec3 published, Vec3 planned) {
            if (mob.equals(this.mob)) {
                this.entered.countDown();
                await(this.released, "the turn was not released");
            }
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 64);
    private final FlatTerrain terrain = new FlatTerrain();
    private final TurnClock clock = new TurnClock(1, SLOT_NANOS);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final MobCells cells = new MobCells(this.publications.slots(), 0);
    private final MobSimulation simulation = new MobSimulation(this.publications, WORKERS, this.clock, _ -> true,
            (_, _) -> this.terrain, FlatTerrain.GROUND, FlatTerrain.RESPONSES, this.cells);
    private final PublishedMobs mobs = new PublishedMobs(this.publications, this.publications.publisher(WORKERS), 0,
            this.cells);

    private final UUID uuid = new UUID(1, 1);
    private final Hold hold = new Hold(this.uuid);

    @AfterEach
    void closePool() {
        // The close waits for a held turn, also when a check has failed.
        this.hold.released.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    @Test
    void aMobAdvancesWithoutAnybodysSignal() {
        MobTurn mob = this.create(this.uuid);
        this.admit(mob, 0);

        awaitTurns(mob, 20);
    }

    /** The neighbour has the same home, which is stuck. */
    @Test
    void aHeldTurnHoldsUpNobodyElseAndIsNotSeen() {
        this.simulation.setGate(this.hold);
        MobTurn held = this.create(this.uuid);
        MobTurn neighbour = this.create(new UUID(1, 2));
        MobBody before = body(held);
        assertTrue(this.mobs.tell(held, FlatTerrain.idle(PUSH)));
        int home = this.admit(held, 0).home();
        await(this.hold.entered, "the turn did not come");

        assertEquals(home, this.admit(neighbour, home).home());
        awaitTurns(neighbour, 20);
        assertEquals(before, body(held));

        this.hold.released.countDown();
        awaitTurns(held, 2);
        assertTrue(body(held).pose().position().x > 0.79);
    }

    @Test
    void aTurnUnderWayDoesNotOverwriteATeleport() {
        this.simulation.setGate(this.hold);
        MobTurn mob = this.create(this.uuid);
        this.admit(mob, 0);
        await(this.hold.entered, "the turn did not come");

        Vec3 elsewhere = new Vec3(8.5, 0.0, -7.5);
        MobPose pose = new MobPose(elsewhere, Vec3.ZERO, 90.0F, 0.0F, 90.0F, true, false, 0.0);
        assertTrue(this.mobs.move(mob, pose, Vec3.ZERO));
        this.hold.released.countDown();

        awaitTurns(mob, 5);
        assertEquals(elsewhere.x, body(mob).pose().position().x, 1.0E-9);
        assertEquals(elsewhere.z, body(mob).pose().position().z, 1.0E-9);
    }

    /** What a turn has found out goes with its pose, and a teleport leaves neither. */
    @Test
    void aPoseComesWithItsEvidence() {
        MobTurn mob = this.create(this.uuid);
        assertNull(body(mob).evidence());
        this.admit(mob, 0);
        await(() -> body(mob).evidence() != null, "a standing mob has no evidence");

        this.simulation.setGate(this.hold);
        await(this.hold.entered, "the turn did not come");
        Vec3 elsewhere = new Vec3(8.5, 0.0, -7.5);
        assertTrue(this.mobs.move(mob, FlatTerrain.body(elsewhere, Vec3.ZERO, true).pose(), Vec3.ZERO));
        assertNull(body(mob).evidence());

        this.hold.released.countDown();
        await(() -> body(mob).evidence() != null, "the mob has no evidence after a teleport");
        MobBody body = body(mob);
        assertEquals(body.pose().position(), Objects.requireNonNull(body.evidence()).position());
        assertEquals(elsewhere.x, body.pose().position().x, 1.0E-9);
    }

    @Test
    void aPushDuringATurnIsInTheNext() {
        this.simulation.setGate(this.hold);
        MobTurn mob = this.create(this.uuid);
        this.admit(mob, 0);
        await(this.hold.entered, "the turn did not come");

        assertTrue(this.mobs.tell(mob, FlatTerrain.idle(PUSH)));
        this.hold.released.countDown();

        await(() -> body(mob).impulse().equals(PUSH), "the push was lost");
        assertTrue(body(mob).pose().position().x > 0.79);
    }

    /** A mob that loads again has the same key, and the last turn of its earlier life is still under way. */
    @Test
    void anOldTurnTouchesNeitherAnEmptySlotNorALaterLife() {
        this.simulation.setGate(this.hold);
        MobTurn old = this.create(this.uuid);
        TurnHandle handle = this.admit(old, 0);
        await(this.hold.entered, "the turn did not come");

        handle.retire();
        this.mobs.retire(old);
        assertNull(old.body());
        MobTurn later = this.create(this.uuid);
        MobBody before = body(later);
        this.mobs.retire(old);
        assertEquals(before, body(later));

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the old turn did not end");
        assertEquals(before, body(later));
        assertNull(old.body());
        assertFalse(handle.signal());
    }

    @Test
    void aStoppedPolicyKeepsTurnsFromAdvancing() {
        MobSimulation stopped = new MobSimulation(this.publications, WORKERS, this.clock, _ -> false,
                (_, _) -> this.terrain, FlatTerrain.GROUND, FlatTerrain.RESPONSES, this.cells);
        MobTurn mob = this.mobs.create(stopped, this.uuid, start(), FlatTerrain.idle(Vec3.ZERO),
                new EntityMotion(), 1);
        assertNotNull(mob);
        // In this thread, which no worker's turn meets here.
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, 0, mob);
        assertNotNull(handle);
        mob.run(handle, 0);

        assertEquals(start(), body(mob));
    }

    /**
     * The held one sees the pose that its neighbour had first, and still publishes what it makes of that after the
     * neighbour has gone. Had it begun again, it would touch nobody and stay where it is.
     */
    @Test
    void touchingMobsSeparateInTheirOwnTurns() {
        this.simulation.setGate(this.hold);
        MobTurn left = this.create(this.uuid);
        MobTurn right = this.create(new UUID(1, 2), new Vec3(1.0, 0.0, 0.5));
        MobBody before = body(left);
        this.admit(left, 0);
        await(this.hold.entered, "the turn did not come");

        this.admit(right, 1);
        double apart = before.pose().position().x + before.traits().width();
        await(() -> body(right).pose().position().x >= apart, "the neighbour did not make way");
        assertEquals(before, body(left));

        this.hold.released.countDown();
        await(() -> body(left).pose().position().x < before.pose().position().x, "the held mob was not pushed");
    }

    @Test
    void aMobThatWalksOnIsInItsNextCellOnly() {
        Vec3 start = new Vec3(1.9, 0.0, 0.5);
        MobTurn mob = this.create(this.uuid, start);
        assertEquals(1, this.entries(mob, start));
        assertTrue(this.mobs.tell(mob, FlatTerrain.idle(PUSH)));
        TurnHandle handle = this.admit(mob, 0);

        // It comes to rest long before that.
        awaitTurns(mob, 40);
        Vec3 end = body(mob).pose().position();
        assertTrue(end.x > 2.0);
        assertEquals(0, this.cellSlots(start));
        assertEquals(1, this.entries(mob, end));

        handle.retire();
        await(() -> this.pool.runningTurns().isEmpty(), "the last turn did not end");
        this.mobs.retire(mob);
        assertNull(mob.body());
        assertEquals(0, this.cellSlots(end));
    }

    /** Neither the cell that it left nor the one that it was about to enter keeps anything of it. */
    @Test
    void aTeleportDuringACrossingLeavesTheMobInOneCell() {
        this.simulation.setGate(this.hold);
        Vec3 start = new Vec3(1.9, 0.0, 0.5);
        Vec3 crossed = start.add(PUSH);
        MobTurn mob = this.create(this.uuid, start);
        assertTrue(this.mobs.tell(mob, FlatTerrain.idle(PUSH)));
        this.admit(mob, 0);
        await(this.hold.entered, "the turn did not come");
        assertEquals(1, this.cellSlots(crossed));
        assertEquals(0, this.entries(mob, crossed));

        Vec3 elsewhere = new Vec3(8.5, 0.0, -7.5);
        assertTrue(this.mobs.move(mob, FlatTerrain.body(elsewhere, Vec3.ZERO, true).pose(), PUSH));
        assertEquals(0, this.cellSlots(start));
        assertEquals(1, this.entries(mob, elsewhere));

        this.hold.released.countDown();
        awaitTurns(mob, 5);
        assertEquals(0, this.cellSlots(start));
        assertEquals(0, this.cellSlots(crossed));
        assertEquals(1, this.entries(mob, elsewhere));
    }

    private MobTurn create(UUID uuid) {
        return this.create(uuid, start().pose().position());
    }

    private MobTurn create(UUID uuid, Vec3 position) {
        MobTurn mob = this.mobs.create(this.simulation, uuid, FlatTerrain.body(position, Vec3.ZERO, true),
                FlatTerrain.idle(Vec3.ZERO), new EntityMotion(), 1);
        return Objects.requireNonNull(mob);
    }

    /** How often the mob is in the cell that has this position. */
    private int entries(MobTurn mob, Vec3 where) {
        int entries = 0;
        for (int shard = 0; shard < MobCells.SHARDS; shard++) {
            CellMembers members = this.cells.members(cellOf(where), shard);
            for (int i = 0; members != null && i < members.size(); i++) {
                if (members.body(i) == mob.bodySlot()) {
                    entries++;
                }
            }
        }
        return entries;
    }

    /** How many slots that cell has, whether or not anything is in them. */
    private int cellSlots(Vec3 where) {
        int slots = 0;
        for (int shard = 0; shard < MobCells.SHARDS; shard++) {
            if (this.publications.slots().find(0, CellMembers.KIND, shard, cellOf(where)) != null) {
                slots++;
            }
        }
        return slots;
    }

    private static long cellOf(Vec3 position) {
        return MobCells.cellOf(FlatTerrain.body(position, Vec3.ZERO, true));
    }

    private TurnHandle admit(MobTurn mob, int home) {
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, home, mob));
        assertTrue(handle.signal());
        return handle;
    }

    private static MobBody start() {
        return FlatTerrain.body(new Vec3(0.5, 0.0, 0.5), Vec3.ZERO, true);
    }

    private static MobBody body(MobTurn mob) {
        return Objects.requireNonNull(mob.body());
    }

    /** Waits for so many more turns, as far as they can be told apart from here. */
    private static void awaitTurns(MobTurn mob, int turns) {
        for (int i = 0; i < turns; i++) {
            long last = body(mob).lastTurn();
            await(() -> body(mob).lastTurn() > last, "the mob has no more turns");
        }
    }
}
