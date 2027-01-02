package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.mob.MobCellsTest.Bodies;
import com.synsenetwork.vanadium.mob.MobCellsTest.Crossing;
import com.synsenetwork.vanadium.publication.AllocatedBytes;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link MobContacts} makes of the bodies in {@link MobCells}. */
@Timeout(60)
final class MobContactsTest {
    private static final int WORKERS = 4;
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final double ROUNDING = 1.0E-6;
    /** Of two bodies half a block apart along one axis: vanilla's push, twice per tick. */
    private static final double HALF_BLOCK_PUSH = 2.0 * 0.05 * Math.sqrt(0.5);

    private final Publications publications = new Publications(WORKERS, 8, 64);
    private final Bodies bodies = new Bodies(this.publications, 0);
    private final MobContacts contacts = new MobContacts(this.bodies.cells);

    @Test
    void touchingBodiesSeparateAsInVanilla() {
        Slot<MobBody> left = this.bodies.create(1, at(0.5, 0.0, 0.5));
        Slot<MobBody> right = this.bodies.create(2, at(1.0, 0.0, 0.5));
        assertPush(-HALF_BLOCK_PUSH, 0.0, this.pull(left, 1));
        assertPush(HALF_BLOCK_PUSH, 0.0, this.pull(right, 1));

        // At the same place there is no direction.
        this.bodies.move(right, at(0.5, 0.0, 0.5));
        assertSame(Vec3.ZERO, this.pull(left, 2));
        // Side by side, and one above the other.
        this.bodies.move(right, at(1.5, 0.0, 0.5));
        assertSame(Vec3.ZERO, this.pull(left, 3));
        this.bodies.move(right, at(1.0, 1.0, 0.5));
        assertSame(Vec3.ZERO, this.pull(left, 4));
    }

    /** Also below zero. */
    @Test
    void bodiesOnBothSidesOfABorderMeet() {
        Slot<MobBody> first = this.bodies.create(1, at(0.0, 0.0, 0.0));
        Slot<MobBody> second = this.bodies.create(2, at(0.0, 0.0, 0.0));
        for (double border : new double[] {-30_000.0, -64.0, -2.0, 0.0, 2.0, 62.0, 64.0, 30_000.0}) {
            for (double y : new double[] {-64.0, -4.0, 0.0, 4.0}) {
                this.bodies.move(first, at(border - 0.25, y - 0.25, border - 0.25));
                this.bodies.move(second, at(border + 0.25, y + 0.25, border + 0.25));
                assertPush(-HALF_BLOCK_PUSH, -HALF_BLOCK_PUSH, this.pull(first, 1));
                assertPush(HALF_BLOCK_PUSH, HALF_BLOCK_PUSH, this.pull(second, 1));
            }
        }
    }

    /** Its reach is exactly a cell's width, and next to zero rounding stretches that over a third cell. */
    @Test
    void theLargestBodyLooksAroundEverywhere() {
        MobTraits traits = new MobTraits(MobCells.MAX_WIDTH, MobCells.MAX_HEIGHT, 1.0F, 0.25F, 0.08, 0.6F, 0.42F, 1.0F,
                1.0F);
        double belowOne = Math.nextDown(1.0);
        MobBody body = MobBody.adopted(traits, at(belowOne, 3.0, belowOne).pose(), 1, 0);
        Slot<MobBody> large = this.bodies.create(1, body);
        assertSame(Vec3.ZERO, this.pull(large, 1));

        this.bodies.create(2, at(1.5, 3.0, belowOne));
        assertPush(-HALF_BLOCK_PUSH, 0.0, this.pull(large, 2));
    }

    /** The crowd is where the index once had the same slots as here. All of what one call looks at is from here. */
    @Test
    void aDistantCrowdTakesNoPartOfTheSample() {
        Slot<MobBody> here = this.bodies.create(0, at(0.5, 0.0, 0.5));
        this.bodies.create(1, at(1.0, 0.0, 0.5));
        for (int id = 2; id < 200; id += 3) {
            this.bodies.create(id, at(64.5, 0.0, 0.5));
            this.bodies.create(id + 1, at(0.5, 8.0, 0.5));
            this.bodies.create(id + 2, at(0.5, 0.0, 64.5));
        }

        assertEquals(2, this.bodies.population(at(0.5, 0.0, 0.5)));
        for (int slot = 1; slot <= 100; slot++) {
            assertPush(-HALF_BLOCK_PUSH, 0.0, this.pull(here, slot));
        }
    }

    @Test
    void levelsHaveNothingInCommon() {
        Slot<MobBody> here = this.bodies.create(1, at(0.5, 0.0, 0.5));
        Bodies otherLevel = new Bodies(this.publications, 1);
        Slot<MobBody> there = otherLevel.create(2, at(1.0, 0.0, 0.5));

        assertSame(Vec3.ZERO, this.pull(here, 1));
        assertSame(Vec3.ZERO, new MobContacts(otherLevel.cells).pull(there, Bodies.body(there), 1));
    }

    @Test
    void aHeldDraftIsSeenOnceItIsPublished() {
        Slot<MobBody> watching = this.bodies.create(1, at(2.0, 0.0, 0.5));
        Slot<MobBody> walking = this.bodies.create(2, at(1.5, 0.0, 0.5));
        Crossing held = this.bodies.draft(walking, at(2.5, 0.0, 0.5));
        assertPush(HALF_BLOCK_PUSH, 0.0, this.pull(watching, 1));

        // The draft doesn't depend on what the watching one does in the cell that it goes to.
        this.bodies.move(watching, at(2.0, 0.0, 0.25));
        this.bodies.move(watching, at(2.0, 0.0, 0.5));
        assertPush(HALF_BLOCK_PUSH, 0.0, this.pull(watching, 2));

        assertEquals(PublishResult.APPLIED, held.publish(1));
        assertPush(-HALF_BLOCK_PUSH, 0.0, this.pull(watching, 3));
    }

    /** Another crossing nearby is under way all the time, so each look is checked by a second one. */
    @Test
    void neighboursCountOnceWhileAnotherCrossingIsHeld() {
        Slot<MobBody> watching = this.bodies.create(1, at(2.0, 0.0, 0.5));
        Slot<MobBody> walking = this.bodies.create(2, at(1.5, 0.0, 0.5));
        Slot<MobBody> distant = this.bodies.create(3, at(9.5, 0.0, 0.5));
        Crossing held = this.bodies.draft(distant, at(10.5, 0.0, 0.5));
        assertEquals(MobCells.UNDER_WAY, this.bodies.cells.settledCrossings(MobCells.areaAt(0, 0)));

        assertPush(HALF_BLOCK_PUSH, 0.0, this.pull(watching, 1));
        this.bodies.move(walking, at(2.5, 0.0, 0.5));
        assertPush(-HALF_BLOCK_PUSH, 0.0, this.pull(watching, 2));
        this.bodies.retire(walking);
        assertSame(Vec3.ZERO, this.pull(watching, 3));
        this.bodies.create(2, at(1.5, 0.0, 0.5));
        assertPush(HALF_BLOCK_PUSH, 0.0, this.pull(watching, 4));
        held.giveUp();
        assertPush(HALF_BLOCK_PUSH, 0.0, this.pull(watching, 5));
    }

    @Test
    void lookingAroundAllocatesNothingWithoutAPush() {
        Slot<MobBody> alone = this.bodies.create(1, at(0.0, 0.0, 0.0));
        MobBody body = Bodies.body(alone);
        assertEquals(0, AllocatedBytes.least(() -> this.contacts.pull(alone, body, 1)));
    }

    @Test
    void aCrowdPushesNoHarderThanItsSampleAndEverybodyGetsATurn() {
        Slot<MobBody> middle = this.bodies.create(0, at(0.5, 0.0, 0.5));
        // These push nobody, because they are at the same place.
        for (int i = 1; i < 200; i++) {
            this.bodies.create(i, at(0.5, 0.0, 0.5));
        }
        this.bodies.create(200, at(1.0, 0.0, 0.5));
        int pushes = 0;
        for (int slot = 1; slot <= 200; slot++) {
            Vec3 push = this.pull(middle, slot);
            assertEquals(push, this.pull(middle, slot));
            if (push.x != 0.0) {
                assertPush(-HALF_BLOCK_PUSH, 0.0, push);
                pushes++;
            }
        }
        assertTrue(pushes > 0 && pushes < 200, "the one that pushes was seen in " + pushes + " turns");

        Slot<MobBody> edge = this.bodies.create(201, at(0.0, 0.0, 0.5));
        Vec3 push = this.pull(edge, 1);
        assertTrue(push.x < 0.0);
        // The one at the right is too far away.
        assertTrue(push.x >= -MobContacts.MAX_OBSERVED * HALF_BLOCK_PUSH - ROUNDING);
    }

    /** Every worker walks its own bodies to and fro over the borders of the same cells while the others look. */
    @Test
    void independentWorkersKeepTheCellsInStep() {
        int bodiesPerWorker = 8;
        int steps = 500;
        List<Slot<MobBody>> crowd = new ArrayList<>();
        for (int i = 0; i < WORKERS * bodiesPerWorker; i++) {
            crowd.add(this.bodies.create(i, walked(i, 0)));
        }

        Threads.runTogether(WORKERS, LIMIT, worker -> {
            MobContacts own = new MobContacts(this.bodies.cells);
            for (int step = 1; step <= steps; step++) {
                for (int i = worker; i < crowd.size(); i += WORKERS) {
                    Slot<MobBody> body = crowd.get(i);
                    Vec3 push = own.pull(body, Bodies.body(body), step);
                    assertTrue(Math.abs(push.x) <= MobContacts.MAX_OBSERVED * 0.1);

                    PublishResult result;
                    do {
                        result = this.bodies.draft(body, walked(i, step)).publish(worker);
                    } while (result == PublishResult.RETRY);
                }
            }
        });

        for (int i = 0; i < crowd.size(); i++) {
            Slot<MobBody> body = crowd.get(i);
            assertEquals(walked(i, steps), Bodies.body(body));
            assertEquals(1, this.entriesNearby(body));
            this.bodies.retire(body);
        }
        for (int x = -4; x <= 2; x += 2) {
            for (int z = -4; z <= 2; z += 2) {
                assertEquals(0, this.bodies.slots(at(x, 0.0, z)));
            }
        }
    }

    /** From -3 to 3 along both axes, for each body in another order. */
    private static MobBody walked(int body, int step) {
        return at((body * 5 + step * 3) % 13 * 0.5 - 3.0, 0.0, (body * 3 + step * 5) % 13 * 0.5 - 3.0);
    }

    private static MobBody at(double x, double y, double z) {
        return Bodies.at(x, y, z);
    }

    private static void assertPush(double x, double z, Vec3 push) {
        assertEquals(x, push.x, ROUNDING);
        assertEquals(0.0, push.y);
        assertEquals(z, push.z, ROUNDING);
    }

    private Vec3 pull(Slot<MobBody> self, long slot) {
        return this.contacts.pull(self, Bodies.body(self), slot);
    }

    /** How often the slot is in the cells that {@link #walked} gets to. */
    private int entriesNearby(Slot<MobBody> slot) {
        int entries = 0;
        for (int x = -4; x <= 2; x += 2) {
            for (int z = -4; z <= 2; z += 2) {
                entries += this.bodies.entries(slot, at(x, 0.0, z));
            }
        }
        return entries;
    }
}
