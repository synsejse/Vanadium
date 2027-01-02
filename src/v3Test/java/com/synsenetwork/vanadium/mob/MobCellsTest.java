package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That {@link MobCells} stay in step with the bodies, share nothing with each other and leave nothing behind. */
@Timeout(60)
final class MobCellsTest {
    private static final int WORKERS = 4;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final Bodies bodies = new Bodies(new Publications(WORKERS, 8, 64), 0);

    /** The bodies of one level, published with their cells as turns do it. Also for {@link MobContactsTest}. */
    static final class Bodies {
        final Publications publications;
        final MobCells cells;
        private final int dimension;

        Bodies(Publications publications, int dimension) {
            this.publications = publications;
            this.cells = new MobCells(publications.slots(), dimension);
            this.dimension = dimension;
        }

        static MobBody at(double x, double y, double z) {
            return FlatTerrain.body(new Vec3(x, y, z), Vec3.ZERO, true);
        }

        static MobBody body(Slot<MobBody> slot) {
            return Objects.requireNonNull(slot.observe().value());
        }

        /** A new life, also where one is already. */
        Slot<MobBody> create(long id, MobBody body) {
            Slot<MobBody> slot = this.publications.slots().slot(new SlotKey<>(this.dimension, MobBody.KIND, 0, id));
            Plan plan = this.publications.newPlan();
            Image<MobBody> before = plan.require(slot);
            plan.create(before, body);
            this.cells.stage(plan, before, body);
            assertEquals(PublishResult.APPLIED, new Crossing(this, plan, before, body).publish(0));
            return slot;
        }

        /** Puts the body elsewhere, or takes it away, once the plan is published. */
        Crossing draft(Slot<MobBody> slot, @Nullable MobBody after) {
            Plan plan = this.publications.newPlan();
            Image<MobBody> before = plan.require(slot);
            if (after == null) {
                plan.retire(before);
            } else {
                plan.update(before, after);
            }
            this.cells.stage(plan, before, after);
            return new Crossing(this, plan, before, after);
        }

        void move(Slot<MobBody> slot, MobBody after) {
            assertEquals(PublishResult.APPLIED, this.draft(slot, after).publish(0));
        }

        void retire(Slot<MobBody> slot) {
            assertEquals(PublishResult.APPLIED, this.draft(slot, null).publish(0));
            assertTrue(this.publications.slots().forget(slot));
        }

        /** By shard, null where nobody is, of the cell where this body would be. */
        List<@Nullable CellMembers> members(MobBody where) {
            List<@Nullable CellMembers> members = new ArrayList<>();
            for (int shard = 0; shard < MobCells.SHARDS; shard++) {
                members.add(this.cells.members(MobCells.cellOf(where), shard));
            }
            return members;
        }

        /** How many bodies are in that cell. */
        int population(MobBody where) {
            int population = 0;
            for (CellMembers members : this.members(where)) {
                population += members == null ? 0 : members.size();
            }
            return population;
        }

        /** How often the slot is in that cell. */
        int entries(Slot<MobBody> slot, MobBody where) {
            int entries = 0;
            for (CellMembers members : this.members(where)) {
                for (int i = 0; members != null && i < members.size(); i++) {
                    if (members.body(i) == slot) {
                        entries++;
                    }
                }
            }
            return entries;
        }

        /** Which part of its cell the body is in. */
        int shardOf(Slot<MobBody> slot) {
            List<@Nullable CellMembers> members = this.members(body(slot));
            for (int shard = 0; shard < members.size(); shard++) {
                CellMembers some = members.get(shard);
                for (int i = 0; some != null && i < some.size(); i++) {
                    if (some.body(i) == slot) {
                        return shard;
                    }
                }
            }
            throw new AssertionError(slot + " is not in its cell");
        }

        /** How many slots that cell has, whether or not anything is in them. */
        int slots(MobBody where) {
            int slots = 0;
            for (int shard = 0; shard < MobCells.SHARDS; shard++) {
                if (this.publications.slots().find(this.dimension, CellMembers.KIND, shard,
                        MobCells.cellOf(where)) != null) {
                    slots++;
                }
            }
            return slots;
        }
    }

    /** A plan that is ready to be published, and what it does. */
    record Crossing(Bodies bodies, Plan plan, Image<MobBody> before, @Nullable MobBody after) {
        PublishResult publish(int worker) {
            try {
                return this.bodies.publications.publisher(worker).publish(this.plan);
            } finally {
                this.giveUp();
            }
        }

        void giveUp() {
            this.bodies.cells.forgetEmpty(this.before, this.after);
        }
    }

    private static MobBody at(double x, double y, double z) {
        return Bodies.at(x, y, z);
    }

    /** Also where the index once had the same slots for both: 64 blocks away along x or z, or 8 along y. */
    @Test
    void crossingsInDistantCellsDoNotMeet() {
        for (Vec3 offset : List.of(new Vec3(64.0, 0.0, 0.0), new Vec3(0.0, 8.0, 0.0), new Vec3(0.0, 0.0, 64.0),
                new Vec3(-64.0, -8.0, -64.0))) {
            Bodies level = new Bodies(new Publications(1, 8, 64), 0);
            MobBody from = at(1.5, 0.0, 0.5);
            MobBody to = at(2.5, 0.0, 0.5);
            MobBody distantFrom = at(1.5 + offset.x, offset.y, 0.5 + offset.z);
            MobBody distantTo = at(2.5 + offset.x, offset.y, 0.5 + offset.z);

            Slot<MobBody> walking = level.create(0, from);
            Crossing held = level.draft(walking, to);
            Set<Integer> shards = new HashSet<>();
            int others = 32;
            for (int id = 1; id <= others; id++) {
                Slot<MobBody> distant = level.create(id, distantFrom);
                shards.add(level.shardOf(distant));
                level.move(distant, distantTo);
            }
            assertEquals(MobCells.SHARDS, shards.size(), "not every part of the cells was changed");

            assertEquals(1, level.population(from));
            assertEquals(others, level.population(distantTo));
            assertEquals(PublishResult.APPLIED, held.publish(0));
            assertEquals(1, level.population(to));
            assertEquals(others, level.population(distantTo));
        }
    }

    @Test
    void lookingMakesNoSlots() {
        MobBody nowhere = at(1000.5, 0.0, 0.5);
        assertEquals(0, this.bodies.population(nowhere));
        assertEquals(0, this.bodies.slots(nowhere));

        Slot<MobBody> alone = this.bodies.create(1, nowhere);
        new MobContacts(this.bodies.cells).pull(alone, nowhere, 1);
        assertEquals(1, this.bodies.slots(nowhere));
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    if (x != 0 || y != 0 || z != 0) {
                        assertEquals(0, this.bodies.slots(at(1000.5 + x * 2, y * 4, 0.5 + z * 2)));
                    }
                }
            }
        }
    }

    @Test
    void aLongWalkLeavesNoSlotsBehind() {
        int steps = 2_000;
        Slot<MobBody> walking = this.bodies.create(1, at(0.5, 0.0, 0.5));
        for (int step = 1; step <= steps; step++) {
            this.bodies.move(walking, at(step * 2 + 0.5, 0.0, 0.5));
        }

        for (int step = 0; step < steps; step++) {
            assertEquals(0, this.bodies.slots(at(step * 2 + 0.5, 0.0, 0.5)));
        }
        MobBody last = at(steps * 2 + 0.5, 0.0, 0.5);
        assertEquals(1, this.bodies.slots(last));
        this.bodies.retire(walking);
        assertEquals(0, this.bodies.slots(last));
    }

    @Test
    void aPlanThatFailsOrIsGivenUpLeavesNoSlots() {
        MobBody start = at(1.5, 0.0, 0.5);
        MobBody failedAt = at(2.5, 0.0, 0.5);
        MobBody givenUpAt = at(1.5, 0.0, -0.5);
        Slot<MobBody> walking = this.bodies.create(1, start);
        Crossing failed = this.bodies.draft(walking, failedAt);
        Crossing givenUp = this.bodies.draft(walking, givenUpAt);
        assertEquals(1, this.bodies.slots(failedAt));
        assertEquals(1, this.bodies.slots(givenUpAt));

        // Within the cell, which is enough to replace the body that both began with.
        this.bodies.move(walking, at(1.25, 0.0, 0.5));
        assertEquals(PublishResult.RETRY, failed.publish(1));
        givenUp.giveUp();
        assertEquals(0, this.bodies.slots(failedAt));
        assertEquals(0, this.bodies.slots(givenUpAt));
        assertEquals(1, this.bodies.entries(walking, start));
    }

    /** The one that fails takes the empty cell away from the other, which finds its way there on its next attempt. */
    @Test
    void anotherPlanOnAForgottenCellBeginsAgain() {
        MobBody start = at(1.5, 0.0, 0.5);
        MobBody target = at(2.5, 0.0, 0.5);
        Slot<MobBody> first = this.bodies.create(0, start);
        Slot<MobBody> second = this.inSameShard(first, start);
        Crossing failing = this.bodies.draft(first, target);
        Crossing waiting = this.bodies.draft(second, target);
        this.bodies.move(first, at(1.25, 0.0, 0.5));

        assertEquals(PublishResult.RETRY, failing.publish(1));
        assertEquals(PublishResult.RETRY, waiting.publish(2));
        assertEquals(0, this.bodies.slots(target));
        this.bodies.move(second, target);
        assertEquals(1, this.bodies.entries(second, target));
    }

    @Test
    void aFailedPlanLeavesAnOccupiedCellAlone() {
        MobBody start = at(1.5, 0.0, 0.5);
        MobBody target = at(2.5, 0.0, 0.5);
        Slot<MobBody> first = this.bodies.create(0, start);
        Slot<MobBody> second = this.inSameShard(first, start);
        Crossing failing = this.bodies.draft(first, target);
        this.bodies.move(second, target);

        assertEquals(PublishResult.RETRY, failing.publish(1));
        assertEquals(1, this.bodies.entries(second, target));
        assertEquals(1, this.bodies.entries(first, start));
        assertEquals(0, this.bodies.entries(first, target));
    }

    /** The cells are read one after the other, and the body is always in the one that isn't being looked at. */
    @Test
    void aCrossingBetweenTwoReadsIsNoticed() {
        MobBody start = at(1.5, 0.0, 0.5);
        MobBody target = at(2.5, 0.0, 0.5);
        Slot<MobBody> walking = this.bodies.create(1, start);
        int area = MobCells.areaAt(0, 0);
        long before = this.bodies.cells.settledCrossings(area);

        assertEquals(0, this.bodies.population(target));
        this.bodies.move(walking, target);
        assertEquals(0, this.bodies.population(start));
        assertNotEquals(before, this.bodies.cells.begunCrossings(area));
    }

    /** It can be published at any time until then, so the cells can't be trusted after a single look. */
    @Test
    void aCrossingIsUnderWayUntilItsPlanIsDone() {
        MobBody start = at(1.5, 0.0, 0.5);
        Slot<MobBody> walking = this.bodies.create(1, start);
        int area = MobCells.areaAt(0, 0);
        long before = this.bodies.cells.settledCrossings(area);
        assertNotEquals(MobCells.UNDER_WAY, before);

        Crossing failed = this.bodies.draft(walking, at(2.5, 0.0, 0.5));
        Crossing givenUp = this.bodies.draft(walking, at(1.5, 0.0, 2.5));
        // Within the cell, which is no crossing of its own.
        this.bodies.move(walking, at(1.25, 0.0, 0.5));
        assertEquals(PublishResult.RETRY, failed.publish(1));
        assertEquals(MobCells.UNDER_WAY, this.bodies.cells.settledCrossings(area));
        givenUp.giveUp();
        assertEquals(before + 2, this.bodies.cells.settledCrossings(area));
    }

    @Test
    void movesWithinACellAreNoCrossings() {
        Slot<MobBody> walking = this.bodies.create(1, at(1.5, 0.0, 0.5));
        int area = MobCells.areaAt(0, 0);
        long before = this.bodies.cells.settledCrossings(area);
        this.bodies.move(walking, at(1.25, 0.0, 0.5));
        assertEquals(before, this.bodies.cells.settledCrossings(area));
    }

    /** Whoever looks at cells of only one of them has to notice it, too. Also below zero. */
    @Test
    void aCrossingCountsInBothAreas() {
        Slot<MobBody> walking = this.bodies.create(1, at(-0.5, 0.0, 0.5));
        int left = MobCells.areaAt(-1, 0);
        int entered = MobCells.areaAt(0, 0);
        assertNotEquals(left, entered);
        long leftBefore = this.bodies.cells.settledCrossings(left);
        long enteredBefore = this.bodies.cells.settledCrossings(entered);

        Crossing held = this.bodies.draft(walking, at(0.5, 0.0, 0.5));
        assertEquals(MobCells.UNDER_WAY, this.bodies.cells.settledCrossings(left));
        assertEquals(MobCells.UNDER_WAY, this.bodies.cells.settledCrossings(entered));
        assertEquals(PublishResult.APPLIED, held.publish(0));
        assertEquals(leftBefore + 1, this.bodies.cells.settledCrossings(left));
        assertEquals(enteredBefore + 1, this.bodies.cells.settledCrossings(entered));
    }

    /** The cell is emptied and has another slot afterwards, with the same mob in it. */
    @Test
    void aLaterLifeInTheSameCellIsNoticed() {
        MobBody body = at(1.5, 0.0, 0.5);
        Slot<MobBody> old = this.bodies.create(1, body);
        int area = MobCells.areaAt(0, 0);
        long before = this.bodies.cells.settledCrossings(area);

        this.bodies.retire(old);
        long retired = this.bodies.cells.settledCrossings(area);
        assertEquals(before + 1, retired);
        Slot<MobBody> later = this.bodies.create(1, body);
        assertEquals(retired + 1, this.bodies.cells.settledCrossings(area));
        assertEquals(0, this.bodies.entries(old, body));
        assertEquals(1, this.bodies.entries(later, body));
    }

    private Slot<MobBody> inSameShard(Slot<MobBody> other, MobBody body) {
        for (int id = 1; id <= 64; id++) {
            Slot<MobBody> slot = this.bodies.create(id, body);
            if (this.bodies.shardOf(slot) == this.bodies.shardOf(other)) {
                return slot;
            }
            this.bodies.retire(slot);
        }
        throw new AssertionError("no body shares a shard with " + other);
    }

    /** Both begin where the body was. The second one leaves no trace of itself in the cell that it chose. */
    @Test
    void ofTwoCrossingsOnlyOneCounts() {
        MobBody start = at(1.5, 0.0, 0.5);
        MobBody right = at(2.5, 0.0, 0.5);
        MobBody back = at(1.5, 0.0, -0.5);
        Slot<MobBody> walking = this.bodies.create(1, start);
        Crossing first = this.bodies.draft(walking, right);
        Crossing second = this.bodies.draft(walking, back);
        assertEquals(PublishResult.APPLIED, first.publish(0));
        assertEquals(PublishResult.RETRY, second.publish(1));

        assertEquals(0, this.bodies.slots(start));
        assertEquals(1, this.bodies.entries(walking, right));
        assertEquals(0, this.bodies.slots(back));
    }

    /** A mob that loads again has the same key, and the last turn of its earlier life is still under way. */
    @Test
    void anOldCrossingDoesNotTouchALaterLife() {
        MobBody start = at(1.5, 0.0, 0.5);
        MobBody target = at(2.5, 0.0, 0.5);
        Slot<MobBody> old = this.bodies.create(1, start);
        Crossing held = this.bodies.draft(old, target);
        this.bodies.retire(old);
        assertEquals(0, this.bodies.slots(start));

        Slot<MobBody> later = this.bodies.create(1, start);
        assertNotSame(old, later);
        assertEquals(PublishResult.RETRY, held.publish(1));
        assertEquals(0, this.bodies.slots(target));
        assertEquals(0, this.bodies.entries(old, start));
        assertEquals(1, this.bodies.entries(later, start));
    }

    /** As when an earlier life could not be taken away in time. */
    @Test
    void aLaterLifeInPlaceOfAnEarlierOneIsThereOnce() {
        Slot<MobBody> body = this.bodies.create(1, at(1.5, 0.0, 0.5));
        long life = body.observe().life();
        assertSame(body, this.bodies.create(1, at(2.5, 0.0, 0.5)));

        assertTrue(body.observe().life() > life);
        assertEquals(0, this.bodies.slots(at(1.5, 0.0, 0.5)));
        assertEquals(1, this.bodies.entries(body, at(2.5, 0.0, 0.5)));
    }

    /** All of them plan before the first one publishes, and nobody has to begin again. */
    @Test
    void movesWithinACrowdedCellDoNotMeet() {
        MobBody start = at(0.5, 0.0, 0.5);
        List<Crossing> moves = new ArrayList<>();
        List<Slot<MobBody>> crowd = new ArrayList<>();
        for (int id = 0; id < 64; id++) {
            crowd.add(this.bodies.create(id, start));
        }
        List<@Nullable CellMembers> before = this.bodies.members(start);
        for (Slot<MobBody> body : crowd) {
            moves.add(this.bodies.draft(body, at(0.75, 0.0, 0.5)));
        }

        Threads.runTogether(WORKERS, LIMIT, worker -> {
            for (int i = worker; i < moves.size(); i += WORKERS) {
                assertEquals(PublishResult.APPLIED, moves.get(i).publish(worker));
            }
        });
        assertEquals(before, this.bodies.members(start));
    }

    @Test
    void aBodyThatSearchesCouldMissIsRefused() {
        assertTrue(MobCells.fits(MobCells.MAX_WIDTH, MobCells.MAX_HEIGHT));
        assertFalse(MobCells.fits(MobCells.MAX_WIDTH + 0.01F, 1.0F));
        assertFalse(MobCells.fits(0.5F, MobCells.MAX_HEIGHT + 0.01F));

        MobTraits traits = new MobTraits(8.0F, 8.0F, 7.0F, 0.25F, 0.08, 0.6F, 0.42F, 1.0F, 1.0F);
        MobBody giant = MobBody.adopted(traits, at(0.5, 0.0, 0.5).pose(), 1, 0);
        Plan plan = this.bodies.publications.newPlan();
        Image<MobBody> before = plan.require(
                this.bodies.publications.slots().slot(new SlotKey<>(0, MobBody.KIND, 0, 1)));
        plan.create(before, giant);
        assertThrows(IllegalArgumentException.class, () -> this.bodies.cells.stage(plan, before, giant));
        this.bodies.cells.forgetEmpty(before, giant);
        assertEquals(0, this.bodies.slots(giant));
        // The refused crossing is over like any other.
        assertEquals(1, this.bodies.cells.settledCrossings(MobCells.areaAt(0, 0)));
    }

    /**
     * All workers move the same bodies between the same few cells, which are emptied and entered all the time while
     * plans on them fail.
     */
    @Test
    void contendedCellsNeitherLoseABodyNorLeaveSlots() {
        int cells = 5;
        int rounds = 2_000;
        List<Slot<MobBody>> walking = new ArrayList<>();
        for (int id = 0; id < 6; id++) {
            walking.add(this.bodies.create(id, at(id % cells * 2 + 0.5, 0.0, 0.5)));
        }

        AtomicInteger applied = new AtomicInteger();
        Threads.runTogether(WORKERS, LIMIT, worker -> {
            for (int round = 0; round < rounds; round++) {
                Slot<MobBody> body = walking.get((round + worker) % walking.size());
                Crossing crossing = this.bodies.draft(body, at((round * 3 + worker) % cells * 2 + 0.5, 0.0, 0.5));
                if (crossing.publish(worker) == PublishResult.APPLIED) {
                    applied.incrementAndGet();
                }
            }
        });

        assertTrue(applied.get() > 0);
        int population = 0;
        for (int cell = 0; cell < cells; cell++) {
            population += this.bodies.population(at(cell * 2 + 0.5, 0.0, 0.5));
        }
        assertEquals(walking.size(), population);
        for (Slot<MobBody> body : walking) {
            assertEquals(1, this.bodies.entries(body, Bodies.body(body)));
            this.bodies.retire(body);
        }
        for (int cell = 0; cell < cells; cell++) {
            assertEquals(0, this.bodies.slots(at(cell * 2 + 0.5, 0.0, 0.5)));
        }
        assertNotEquals(MobCells.UNDER_WAY, this.bodies.cells.settledCrossings(MobCells.areaAt(0, 0)));
    }
}
