package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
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

/** The meals and eggs that a body's turns decide on, without a level. */
@Timeout(60)
final class MobChoresTest {
    private static final double ROUNDING = 1.0E-6;
    private static final double DESCENT = 0.6;

    /** The ground of {@link FlatTerrain} is what there is to eat. */
    private static final Pasture PASTURE = new Pasture(new boolean[3], new boolean[] {false, true, false});
    /** Solid, and nothing to eat. */
    private static final TerrainBlock BARE = new TerrainBlock(0, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);

    /** Both coordinates are negative, where a block isn't what the position is cut off to. */
    private static final Vec3 PLACE = new Vec3(-3.5, 0.0, -0.5);
    private static final long PLACE_BLOCK = BlockPos.asLong(-4, 0, -1);

    private static final int MIN_EGG_TURNS = 6000;

    private final FlatTerrain terrain = new FlatTerrain();
    private final MobMotion motion = new MobMotion(FlatTerrain.GROUND);

    @Test
    void aMealTakesOneBiteWhereTheSheepStands() {
        MobBody sheep = sheep(MobChores.NONE.beginMeal(0));
        for (int slot = 1; slot < MobChores.TURNS_BEFORE_BITE; slot++) {
            sheep = this.advance(sheep, slot);
        }
        assertEquals(0, chores(sheep).bites());

        for (int slot = MobChores.TURNS_BEFORE_BITE; slot < MobChores.MEAL_TURNS; slot++) {
            sheep = this.advance(sheep, slot);
            assertEquals(1, chores(sheep).bites());
            assertTrue(chores(sheep).isEating());
        }
        assertEquals(PLACE_BLOCK, chores(sheep).biteBlock());

        sheep = this.advance(sheep, MobChores.MEAL_TURNS);
        assertFalse(chores(sheep).isEating());
        assertEquals(1, chores(sheep).bites());
        assertEquals(1, chores(sheep).meals());
        assertEquals(PLACE, sheep.pose().position());
    }

    @Test
    void whatIsGoneBeforeTheBiteIsNotEaten() {
        MobBody sheep = this.advance(sheep(MobChores.NONE.beginMeal(0)), 1);
        this.terrain.put(-4, -1, -1, BARE);
        for (int slot = 2; slot <= MobChores.MEAL_TURNS; slot++) {
            sheep = this.advance(sheep, slot);
        }

        assertEquals(0, chores(sheep).bites());
        assertFalse(chores(sheep).isEating());
    }

    /** A worker that is late only takes the newest slot. */
    @Test
    void missedSlotsLoseNoBite() {
        MobBody sheep = this.advance(sheep(MobChores.NONE.beginMeal(0)), 10 * MobChores.MEAL_TURNS);
        assertEquals(1, chores(sheep).bites());
        assertFalse(chores(sheep).isEating());
    }

    @Test
    void aStrollEndsWhereAMealBegins() {
        MobBody sheep = sheep(MobChores.NONE);
        MobIntent walk = sheep.intent().walkTo(5.5, -0.5, 200).withChores(MobChores.NONE.beginMeal(0));
        sheep = new MobBody(sheep.traits(), sheep.pose(), walk, Vec3.ZERO, 0, 0.0, 0, false);

        sheep = this.advance(sheep, 1);
        assertFalse(sheep.intent().isWalking());
        assertEquals(PLACE, sheep.pose().position());
    }

    @Test
    void onlyAGrazerOnPastureBeginsMeals() {
        MobBody sheep = sheep(MobChores.NONE);
        MobBody pig = FlatTerrain.body(PLACE, Vec3.ZERO, true);
        for (int slot = 1; slot <= 20_000; slot++) {
            sheep = this.advance(sheep, slot);
            pig = this.advance(pig, slot);
        }
        assertTrue(chores(sheep).meals() > 0, "it never ate");
        assertEquals(MobChores.NONE, chores(pig));

        this.terrain.put(-4, -1, -1, BARE);
        MobBody hungry = sheep(MobChores.NONE);
        for (int slot = 1; slot <= 20_000; slot++) {
            hungry = this.advance(hungry, slot);
        }
        assertEquals(0, chores(hungry).meals());
    }

    @Test
    void anEggComesWhenItIsDueAndTheNextOneLater() {
        MobBody chicken = body(FlatTerrain.TRAITS, MobChores.laying(5));
        chicken = this.advance(chicken, 4);
        assertEquals(0, chores(chicken).eggs());

        chicken = this.advance(chicken, 7);
        assertEquals(1, chores(chicken).eggs());
        long wait = chores(chicken).eggSlot() - 7;
        assertTrue(wait >= MIN_EGG_TURNS && wait < 2 * MIN_EGG_TURNS, () -> "the next egg comes after " + wait);

        chicken = this.advance(chicken, 8);
        assertEquals(1, chores(chicken).eggs());
    }

    @Test
    void aChickenGlidesAsInVanilla() {
        MobTraits pig = FlatTerrain.TRAITS;
        MobTraits traits = new MobTraits(pig.width(), pig.height(), pig.eyeHeight(), pig.movementSpeed(),
                pig.strollSpeed(), pig.gravity(), pig.stepHeight(), pig.jumpPower(), pig.frictionModifier(),
                pig.airDragModifier(), DESCENT, null);
        MobBody chicken = FlatTerrain.body(new Vec3(0.5, 5.0, 0.5), Vec3.ZERO, false).withTraits(traits);

        chicken = this.advance(chicken, 1);
        double first = -0.08 * 0.98F * DESCENT;
        assertEquals(first, chicken.pose().velocity().y, ROUNDING);

        chicken = this.advance(chicken, 2);
        assertEquals(5.0 + first, chicken.pose().position().y, ROUNDING);
        assertEquals((first - 0.08) * 0.98F * DESCENT, chicken.pose().velocity().y, ROUNDING);
    }

    @Test
    void aTeleportInterruptsNeitherAMealNorAnEgg() {
        MobChores chores = MobChores.laying(50).beginMeal(0);
        MobBody moved = sheep(chores).movedTo(FlatTerrain.body(Vec3.ZERO, Vec3.ZERO, true).pose(), Vec3.ZERO);
        assertEquals(chores, chores(moved));
    }

    /** The turn that bites and lays is thrown away once, after everything was worked out. */
    @Test
    void aRefusedTurnCountsItsBiteAndItsEggOnce() {
        Publications publications = new Publications(2, 8, 64);
        MobCells cells = new MobCells(publications.slots(), 0);
        TurnClock clock = new TurnClock(1, TimeUnit.MILLISECONDS.toNanos(5));
        MobSimulation simulation = new MobSimulation(publications, 1, clock, _ -> true, (_, _) -> this.terrain,
                FlatTerrain.GROUND, FlatTerrain.RESPONSES, cells);
        PublishedMobs mobs = new PublishedMobs(publications, publications.publisher(1), 0, cells);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        simulation.setGate((_, _, _) -> {
            entered.countDown();
            await(released, "the turn was not released");
        });

        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        try (TurnPool pool = new TurnPool(1, 8, 1, (_, thrown) -> failure.set(thrown))) {
            try {
                MobChores due = new MobChores(0, 0, 1, 0, 0, 0, 0);
                MobTurn mob = Objects.requireNonNull(mobs.create(simulation, new UUID(1, 1), sheep(due),
                        FlatTerrain.idle(Vec3.ZERO), new EntityMotion(), 1));
                TurnHandle handle = Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, 0, mob));
                assertTrue(handle.signal());
                await(entered, "the turn did not come");

                MobPose elsewhere = FlatTerrain.body(new Vec3(8.5, 0.0, -7.5), Vec3.ZERO, true).pose();
                assertTrue(mobs.move(mob, elsewhere, Vec3.ZERO));
                assertEquals(due, chores(body(mob)));
                released.countDown();

                for (int turn = 0; turn < 5; turn++) {
                    long last = body(mob).lastTurn();
                    await(() -> body(mob).lastTurn() > last, "the mob has no more turns");
                }
                assertEquals(1, chores(body(mob)).bites());
                assertEquals(1, chores(body(mob)).eggs());
                assertEquals(BlockPos.asLong(8, 0, -8), chores(body(mob)).biteBlock());
            } finally {
                // The close waits for a held turn, also when a check has failed.
                released.countDown();
            }
        }
        assertNull(failure.get());
    }

    private MobBody advance(MobBody body, long slot) {
        MobBody next = this.motion.advance(body, FlatTerrain.idle(Vec3.ZERO), this.terrain, slot, Vec3.ZERO);
        assertNotNull(next);
        assertFalse(next.handedBack());
        return next;
    }

    private static MobBody sheep(MobChores chores) {
        return body(FlatTerrain.TRAITS.withPasture(PASTURE), chores);
    }

    private static MobBody body(MobTraits traits, MobChores chores) {
        return FlatTerrain.body(PLACE, Vec3.ZERO, true).withTraits(traits).withChores(chores);
    }

    private static MobBody body(MobTurn mob) {
        return Objects.requireNonNull(mob.body());
    }

    private static MobChores chores(MobBody body) {
        return body.intent().chores();
    }
}
