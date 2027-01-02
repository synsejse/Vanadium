package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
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

/** Shoots with the whole motion of a body like a skeleton's. No arrow flies: a shot is what its turns ask for. */
@Timeout(60)
final class BowPursuitTest {
    private static final MobTraits TRAITS =
            new MobTraits(0.6F, 1.99F, 1.74F, 0.25F, 0.08, 0.6F, 0.42F, 1.0F, 1.0F);
    private static final double STANDING_Y = -0.08 * 0.98F;

    private static final int PLAYER = 7;
    private static final int OTHER_PLAYER = 8;

    /** Vanilla's, unless the game is hard. */
    private static final int INTERVAL = 40;
    private static final int CYCLE = INTERVAL + BowAim.DRAW_TURNS;

    private final FlatTerrain terrain = new FlatTerrain();
    private final MobMotion motion = new MobMotion(FlatTerrain.GROUND);

    @Test
    void anArcherShootsAsOftenAsInVanilla() {
        MobBody body = archer(0.5, 0);
        List<Long> shots = new ArrayList<>();
        for (int turn = 1; turn <= 1 + 3 * CYCLE; turn++) {
            body = this.advance(body, player(PLAYER, 10.5, 0.0));
            if (aim(body).shotSlot() == turn) {
                shots.add(aim(body).shotSlot());
                assertFalse(aim(body).isDrawing());
            }
        }
        long first = 1 + BowAim.DRAW_TURNS;
        assertEquals(List.of(first, first + CYCLE, first + 2 * CYCLE), shots);
    }

    /** What vanilla's goal still had to wait when the turns began. */
    @Test
    void theFirstDrawWaits() {
        MobBody body = archer(0.5, 15);
        for (int turn = 1; turn < 15; turn++) {
            body = this.advance(body, player(PLAYER, 10.5, 0.0));
            assertFalse(aim(body).isDrawing());
        }
        assertEquals(15, aim(this.advance(body, player(PLAYER, 10.5, 0.0))).drawSlot());
    }

    @Test
    void aDrawnBowWaitsForPreyThatHides() {
        Prey prey = player(PLAYER, 10.5, 0.0);
        MobBody body = this.advance(archer(0.5, 0), prey);
        for (int turn = 0; turn < 2 * BowAim.DRAW_TURNS; turn++) {
            body = this.advance(body, prey.hidden());
            assertTrue(aim(body).isDrawing());
            assertEquals(BowAim.NONE, aim(body).shotSlot());
        }

        body = this.advance(body, prey);
        assertEquals(body.lastTurn(), aim(body).shotSlot());
    }

    @Test
    void anArcherLowersItsBowWhenThePreyStaysAway() {
        Prey prey = player(PLAYER, 10.5, 0.0);
        MobBody body = this.advance(archer(0.5, 0), prey);
        for (int turn = 0; turn < 70; turn++) {
            body = this.advance(body, prey.hidden());
        }
        assertFalse(aim(body).isDrawing());
        assertEquals(BowAim.NONE, aim(body).shotSlot());
    }

    /** Vanilla backs away from prey within half of its radius, and goes around it all along. */
    @Test
    void anArcherStrafesInsteadOfComingNearer() {
        Prey prey = player(PLAYER, 5.5, 0.0);
        MobBody body = archer(0.5, 0);
        double widest = 0.0;
        for (int turn = 0; turn < 400; turn++) {
            body = this.advance(body, prey);
            widest = Math.max(widest, Math.abs(body.pose().position().z - 0.5));
        }
        double distance = body.pose().position().distanceTo(prey.position());
        assertTrue(distance > 6.0 && distance < 15.0, () -> "it is " + distance + " blocks away");
        assertTrue(widest > 1.0, "it never went sideways");
        assertFalse(body.intent().isWalking());
    }

    /** It neither gets its feet wet nor goes back to vanilla, and its arrows get across. */
    @Test
    void anArcherOnAnIslandStaysThereAndShoots() {
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                if (Math.max(Math.abs(x), Math.abs(z)) > 3) {
                    this.terrain.put(x, -1, z, FlatTerrain.WATER);
                }
            }
        }
        MobBody body = archer(0.5, 0);
        for (int turn = 0; turn < 600; turn++) {
            body = this.advance(body, player(PLAYER, 10.5, 0.0));
            Vec3 position = body.pose().position();
            assertTrue(Math.abs(position.x - 0.5) < 3.5 && Math.abs(position.z - 0.5) < 3.5,
                    () -> "it left the island for " + position);
        }
        assertTrue(aim(body).shotSlot() > 600 - CYCLE);
    }

    /** Otherwise the server thread could take a shot at somebody for one at their neighbour. */
    @Test
    void aShotDoesNotCountForOtherPrey() {
        MobBody body = this.untilShot(archer(0.5, 0));
        long next = aim(body).nextDraw();

        body = this.advance(body, player(OTHER_PLAYER, 10.5, 2.0));
        assertEquals(OTHER_PLAYER, body.intent().hunt().prey());
        assertEquals(BowAim.NONE, aim(body).shotSlot());
        assertEquals(next, aim(body).nextDraw());
        assertFalse(aim(body).isDrawing());
    }

    @Test
    void aTeleportAndTheEndOfAHuntForgetTheShotButNotTheWait() {
        MobBody body = this.untilShot(archer(0.5, 0));
        BowAim rested = aim(body).rest();
        assertEquals(aim(body).nextDraw(), rested.nextDraw());

        assertEquals(MobHunt.NONE.withAim(rested), body.movedTo(archer(3.5, 0).pose(), Vec3.ZERO).intent().hunt());
        assertEquals(MobHunt.NONE.withAim(rested), this.advance(body, null).intent().hunt());
    }

    /** On a real pool, where both have the same home. The held turn has drafted a step that nobody may see. */
    @Test
    void aHeldArcherKeepsNobodyElseFromMovingAndShooting() {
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
                MobTurn held = create(mobs, simulation, heldId, 0.5);
                MobBody before = body(held);
                int home = admit(pool, held, 0).home();
                await(entered, "the turn did not come");

                MobTurn other = create(mobs, simulation, new UUID(1, 2), 2.5);
                Vec3 start = body(other).pose().position();
                admit(pool, other, home);
                await(() -> aim(body(other)).shotSlot() != BowAim.NONE, "the other archer did not shoot");
                await(() -> body(other).pose().position().distanceTo(start) > 0.1, "the other archer did not move");
                assertEquals(before, body(held));

                released.countDown();
                await(() -> aim(body(held)).shotSlot() != BowAim.NONE, "the released archer did not shoot");
            } finally {
                // The close waits for a held turn, also when a check has failed.
                released.countDown();
            }
        }
        assertNull(failure.get());
    }

    private static MobTurn create(PublishedMobs mobs, MobSimulation simulation, UUID id, double x) {
        return Objects.requireNonNull(mobs.create(simulation, id, archer(x, 0), input(player(PLAYER, 10.5, 0.0)),
                new EntityMotion(), 1));
    }

    private static TurnHandle admit(TurnPool pool, MobTurn mob, int home) {
        TurnHandle handle = Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, home, mob));
        assertTrue(handle.signal());
        return handle;
    }

    private static MobBody body(MobTurn mob) {
        return Objects.requireNonNull(mob.body());
    }

    private static BowAim aim(MobBody body) {
        return Objects.requireNonNull(body.intent().hunt().aim());
    }

    private MobBody untilShot(MobBody body) {
        for (int turn = 0; turn < CYCLE && aim(body).shotSlot() == BowAim.NONE; turn++) {
            body = this.advance(body, player(PLAYER, 10.5, 0.0));
        }
        assertEquals(body.lastTurn(), aim(body).shotSlot());
        return body;
    }

    private MobBody advance(MobBody body, @Nullable Prey prey) {
        MobBody next = this.motion.advance(body, input(prey), this.terrain, body.lastTurn() + 1, Vec3.ZERO);
        assertNotNull(next);
        assertFalse(next.handedBack(), () -> "handed back at " + next.pose().position());
        return next;
    }

    /** @param nextDraw the slot of its first draw at the earliest */
    private static MobBody archer(double x, long nextDraw) {
        MobPose pose = new MobPose(new Vec3(x, 0.0, 0.5), new Vec3(0.0, STANDING_Y, 0.0), 0.0F, 0.0F, 0.0F, true,
                false, 0.0);
        return MobBody.adopted(TRAITS, pose, 1, 0).withHunt(MobHunt.NONE.withAim(BowAim.resting(INTERVAL, nextDraw)));
    }

    private static Prey player(int entity, double x, double z) {
        return new Prey(entity, new Vec3(x, 0.0, z + 0.5), 0.6F, 1.8F, 1.62F);
    }

    /** Without prey the body doesn't stroll either. */
    private static HostInput input(@Nullable Prey prey) {
        return new HostInput(Vec3.ZERO, true, null, 0.0, 0.0, prey);
    }
}
