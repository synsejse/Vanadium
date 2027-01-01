package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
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

/** Hunts with the whole motion of a body as large and fast as a zombie, and no server thread to correct them. */
@Timeout(60)
final class MobPursuitTest {
    private static final MobTraits TRAITS =
            new MobTraits(0.6F, 1.95F, 1.74F, 0.23F, 0.08, 0.6F, 0.42F, 1.0F, 1.0F);
    private static final double STANDING_Y = -0.08 * 0.98F;

    private static final int PLAYER = 7;
    private static final int OTHER_PLAYER = 8;

    /** More than any hunt here takes. */
    private static final int MAX_TURNS = 1000;

    private final FlatTerrain terrain = new FlatTerrain();
    private final MobMotion motion = new MobMotion(FlatTerrain.GROUND);

    @Test
    void aHunterGoesStraightToItsPrey() {
        Prey prey = player(PLAYER, 8.5, 0.0, 0.5);
        MobBody body = this.untilItReaches(hunter(0.5), prey);
        assertEquals(PLAYER, body.intent().hunt().prey());
        assertNull(body.intent().route());

        // Near enough for vanilla's range, too, if it goes on.
        for (int turn = 0; turn < 40; turn++) {
            body = this.advance(body, prey);
        }
        assertTrue(prey.isWithin(TRAITS.box(body.pose().position()), 0.8));
        assertEquals(-90.0F, body.pose().yRot(), 5.0F);
    }

    @Test
    void aHunterTurnsAfterPreyThatRuns() {
        MobBody body = hunter(0.5);
        for (int turn = 0; turn < 60; turn++) {
            body = this.advance(body, player(PLAYER, 6.5, 0.0, 0.5));
        }
        this.untilItReaches(body, player(PLAYER, 6.5, 0.0, -9.5));
    }

    /** The prey walks along behind the wall, which must neither stop the hunter nor send it back to the wall. */
    @Test
    void aHunterStaysOnItsWayWhilePreyMovesBehindAWall() {
        this.putWall(3, 3);
        MobBody body = hunter(0.5);
        boolean followed = false;
        for (int turn = 0; turn < MAX_TURNS && !body.intent().hunt().reaches(); turn++) {
            MobRoute before = body.intent().route();
            body = this.advance(body, player(PLAYER, 8.5, 0.0, 0.5 + Math.min(4.0, turn * 0.03)));
            followed |= before instanceof MobRoute.Path;
            if (before instanceof MobRoute.Path path && !path.isLastStep()) {
                assertNotNull(body.intent().route(), "the hunter went back to the wall");
            }
        }
        assertTrue(followed, "no way was ever found");
        assertTrue(body.intent().hunt().reaches(), "the prey was never reached");
    }

    @Test
    void aHunterWithoutPreyForgetsTheHunt() {
        this.putWall(3, 3);
        MobBody body = hunter(0.5);
        for (int turn = 0; turn < MAX_TURNS && body.intent().route() == null; turn++) {
            body = this.advance(body, player(PLAYER, 8.5, 0.0, 0.5));
        }
        assertNotNull(body.intent().route());

        body = this.advance(body, null);
        assertEquals(MobHunt.NONE, body.intent().hunt());
        assertFalse(body.intent().isWalking());
        assertNull(body.intent().route());
    }

    @Test
    void otherPreyEndsTheOldWay() {
        this.putWall(3, 3);
        MobBody body = hunter(0.5);
        for (int turn = 0; turn < MAX_TURNS && body.intent().route() == null; turn++) {
            body = this.advance(body, player(PLAYER, 8.5, 0.0, 0.5));
        }

        body = this.advance(body, player(OTHER_PLAYER, -8.5, 0.0, 0.5));
        assertEquals(OTHER_PLAYER, body.intent().hunt().prey());
        assertNull(body.intent().route());
        this.untilItReaches(body, player(OTHER_PLAYER, -8.5, 0.0, 0.5));
    }

    /** A hit that was asked for before a teleport must not count after it. */
    @Test
    void aMovedHunterAsksForNoHit() {
        MobBody body = this.untilItReaches(hunter(0.5), player(PLAYER, 3.5, 0.0, 0.5));
        MobBody moved = body.movedTo(hunter(-9.5).pose(), Vec3.ZERO);
        assertEquals(MobHunt.NONE, moved.intent().hunt());
        assertFalse(this.advance(moved, player(PLAYER, 3.5, 0.0, 0.5)).intent().hunt().reaches());
    }

    /** There may be a way that vanilla knows, such as through a door. */
    @Test
    void aHunterInAPenIsHandedBack() {
        this.putWall(-3, 3);
        this.putWall(3, 3);
        for (int x = -3; x <= 3; x++) {
            for (int y = 0; y <= 1; y++) {
                this.terrain.put(x, y, -3, FlatTerrain.STONE);
                this.terrain.put(x, y, 3, FlatTerrain.STONE);
            }
        }
        this.assertHandedBack(hunter(0.5), player(PLAYER, 8.5, 0.0, 0.5));
    }

    @Test
    void preyOnAnotherFloorIsForVanilla() {
        this.assertHandedBack(hunter(0.5), player(PLAYER, 2.5, 5.0, 0.5));
    }

    /** The server thread moves the range along, and a hunter waits for that as long as it takes. */
    @Test
    void aHunterStaysInItsRange() {
        Prey prey = player(PLAYER, 30.5, 0.0, 0.5);
        MobBody body = hunter(0.5);
        for (int turn = 0; turn < MAX_TURNS; turn++) {
            body = this.advance(body, prey);
            assertTrue(body.pose().position().x < HostInput.RANGE);
        }
        assertTrue(body.pose().position().x > HostInput.RANGE - 2.0);
        assertFalse(body.intent().hunt().reaches());

        HostInput further = new HostInput(Vec3.ZERO, true, null, 24.0, 0.0, prey);
        for (int turn = 0; turn < MAX_TURNS && !body.intent().hunt().reaches(); turn++) {
            body = this.motion.advance(body, further, this.terrain, body.lastTurn() + 1, Vec3.ZERO);
            assertNotNull(body);
            assertFalse(body.handedBack());
        }
        assertTrue(body.intent().hunt().reaches());
    }

    /** Terrain that never comes is no reason to give up: the server thread decides how long there is prey. */
    @Test
    void aHunterWaitsForMissingTerrain() {
        TerrainView partly = (x, y, z) -> x == 1 ? null : this.terrain.section(x, y, z);
        Prey prey = player(PLAYER, 20.5, 0.0, 0.5);
        HostInput input = new HostInput(Vec3.ZERO, true, null, 16.0, 0.0, prey);
        MobBody body = hunter(12.5);
        int waiting = 0;
        for (int slot = 1; slot <= MAX_TURNS; slot++) {
            MobBody next = this.motion.advance(body, input, partly, slot, Vec3.ZERO);
            if (next == null) {
                // A missing section postpones the turn. The last published pose remains visible.
                waiting++;
                continue;
            }
            assertEquals(0, waiting);
            assertFalse(next.handedBack());
            body = next;
        }
        assertTrue(waiting > 1);
        assertTrue(body.pose().position().x > 12.5 && body.pose().position().x < 16.0);

        for (int slot = MAX_TURNS + 1; slot <= MAX_TURNS * 2 && !body.intent().hunt().reaches(); slot++) {
            body = this.motion.advance(body, input, this.terrain, slot, Vec3.ZERO);
            assertNotNull(body);
            assertFalse(body.handedBack());
        }
        assertTrue(body.intent().hunt().reaches());
    }

    /** Also over a worker that other bodies have used in between. */
    @Test
    void theSameSightGivesTheSameHunt() {
        MobMotion other = new MobMotion(FlatTerrain.GROUND);
        MobBody first = hunter(0.5);
        MobBody second = first;
        for (int turn = 1; turn <= 200; turn++) {
            HostInput input = input(player(PLAYER, 8.5, 0.0, 0.5 + turn * 0.02));
            first = this.motion.advance(first, input, this.terrain, turn, Vec3.ZERO);
            second = other.advance(second, input, this.terrain, turn, Vec3.ZERO);
            assertNotNull(second);
            other.advance(hunter(-5.5), input(player(OTHER_PLAYER, -9.5, 0.0, 0.5)), this.terrain, turn, Vec3.ZERO);
            assertEquals(first, second);
        }
    }

    @Test
    void reachIsMeasuredFromBoxToBox() {
        Prey prey = player(PLAYER, 2.0, 0.0, 0.5);
        // Both are 0.6 blocks wide.
        assertTrue(prey.isWithin(TRAITS.box(new Vec3(0.5, 0.0, 0.5)), 0.91));
        assertFalse(prey.isWithin(TRAITS.box(new Vec3(0.5, 0.0, 0.5)), 0.89));
        assertFalse(prey.isWithin(TRAITS.box(new Vec3(1.5, 2.0, 0.5)), 1.0));
        assertTrue(prey.isNear(player(PLAYER, 2.2, 0.0, 0.5), 0.25));
        assertFalse(prey.isNear(player(PLAYER, 2.3, 0.0, 0.5), 0.25));
        assertFalse(prey.isNear(player(OTHER_PLAYER, 2.0, 0.0, 0.5), 0.25));
    }

    /**
     * On a real pool, where both hunters have the same home. The held one has drafted a step towards prey that is gone
     * by the time it is let go.
     */
    @Test
    void aHeldHunterHoldsUpNobodyElseAndLearnsThatItsPreyIsGone() {
        int workers = 2;
        UUID heldId = new UUID(1, 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        Publications publications = new Publications(workers + 1, 8, 64);
        MobCells cells = new MobCells(publications.slots(), 0);
        MobSimulation simulation = new MobSimulation(publications, workers,
                new TurnClock(1, TimeUnit.MILLISECONDS.toNanos(5)), _ -> true, (_, _) -> this.terrain,
                FlatTerrain.GROUND, FlatTerrain.RESPONSES, cells);
        PublishedMobs mobs = new PublishedMobs(publications, publications.publisher(workers), 0, cells);
        simulation.setGate((mob, _, _) -> {
            if (mob.equals(heldId)) {
                entered.countDown();
                await(released, "the turn was not released");
            }
        });

        try (TurnPool pool = new TurnPool(workers, 64, 1, (_, thrown) -> failure.set(thrown))) {
            try {
                MobTurn held = create(mobs, simulation, heldId, 0.5, player(PLAYER, 6.5, 0.0, 0.5));
                MobBody before = body(held);
                int home = admit(pool, held, 0).home();
                await(entered, "the turn did not come");

                MobTurn other = create(mobs, simulation, new UUID(1, 2), 2.5, player(PLAYER, 6.5, 0.0, 0.5));
                admit(pool, other, home);
                await(() -> body(other).intent().hunt().reaches(), "the other hunter did not get to the prey");
                assertEquals(before, body(held));

                assertTrue(mobs.tell(held, input(null)));
                released.countDown();
                await(() -> body(held).lastTurn() > before.lastTurn()
                        && body(held).intent().hunt().equals(MobHunt.NONE), "the hunt did not end");
                assertFalse(body(held).intent().isWalking());
                assertTrue(body(held).pose().position().x < 1.0);
            } finally {
                // The close waits for a held turn, also when a check has failed.
                released.countDown();
            }
        }
        assertNull(failure.get());
    }

    private static MobTurn create(PublishedMobs mobs, MobSimulation simulation, UUID id, double x, Prey prey) {
        return Objects.requireNonNull(mobs.create(simulation, id, hunter(x), input(prey), new EntityMotion(), 1));
    }

    private static TurnHandle admit(TurnPool pool, MobTurn mob, int home) {
        TurnHandle handle = Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, home, mob));
        assertTrue(handle.signal());
        return handle;
    }

    private static MobBody body(MobTurn mob) {
        return Objects.requireNonNull(mob.body());
    }

    private void assertHandedBack(MobBody body, Prey prey) {
        for (int turn = 0; turn < MAX_TURNS && !body.handedBack(); turn++) {
            body = this.motion.advance(body, input(prey), this.terrain, body.lastTurn() + 1, Vec3.ZERO);
            assertNotNull(body);
            assertFalse(body.intent().hunt().reaches());
        }
        assertTrue(body.handedBack(), "the hunter never gave up");
    }

    private MobBody untilItReaches(MobBody body, Prey prey) {
        for (int turn = 0; turn < MAX_TURNS && !body.intent().hunt().reaches(); turn++) {
            body = this.advance(body, prey);
        }
        assertTrue(body.intent().hunt().reaches(), "the prey was never reached");
        return body;
    }

    private MobBody advance(MobBody body, @Nullable Prey prey) {
        MobBody next = this.motion.advance(body, input(prey), this.terrain, body.lastTurn() + 1, Vec3.ZERO);
        assertNotNull(next);
        assertFalse(next.handedBack(), () -> "handed back at " + next.pose().position());
        return next;
    }

    private void putWall(int blockX, int halfWidth) {
        for (int z = -halfWidth; z <= halfWidth; z++) {
            this.terrain.put(blockX, 0, z, FlatTerrain.STONE);
            this.terrain.put(blockX, 1, z, FlatTerrain.STONE);
        }
    }

    private static MobBody hunter(double x) {
        MobPose pose = new MobPose(new Vec3(x, 0.0, 0.5), new Vec3(0.0, STANDING_Y, 0.0), 0.0F, 0.0F, 0.0F, true,
                false, 0.0);
        return MobBody.adopted(TRAITS, pose, 1, 0);
    }

    private static Prey player(int entity, double x, double y, double z) {
        return new Prey(entity, new Vec3(x, y, z), 0.6F, 1.8F, 1.62F);
    }

    /** Without prey the body doesn't stroll either. */
    private static HostInput input(@Nullable Prey prey) {
        return new HostInput(Vec3.ZERO, true, null, 0.0, 0.0, prey);
    }
}
