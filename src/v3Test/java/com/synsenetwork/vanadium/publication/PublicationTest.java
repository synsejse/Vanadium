package com.synsenetwork.vanadium.publication;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PublicationTest {
    private static final Kind<Integer> COUNT = Kind.saved(1, "count");

    private final StepPauses pauses = new StepPauses();
    private final Publications publications = new Publications(3, 4, 8, this.pauses);
    private final Slot<Integer> a = this.slot(-1);
    private final Slot<Integer> b = this.slot(0);
    private final Slot<Integer> c = this.slot(1);

    private Slot<Integer> slot(long position) {
        return this.publications.slots().slot(new SlotKey<>(0, COUNT, position));
    }

    private void create(Slot<Integer> slot, int value) {
        Plan plan = this.publications.newPlan();
        plan.create(plan.require(slot), value);
        assertEquals(PublishResult.APPLIED, this.publications.publisher(2).publish(plan));
    }

    /** A plan that requires one slot and adds to another. */
    private Plan addAfterReading(Slot<Integer> read, Slot<Integer> changed) {
        Plan plan = this.publications.newPlan();
        plan.require(read);
        Image<Integer> before = plan.require(changed);
        plan.update(before, before.value() + 1);
        return plan;
    }

    private PublishResult publish(int publisher, Plan plan) {
        return this.publications.publisher(publisher).publish(plan);
    }

    @Test
    void livesAndRevisionsTellVersionsApart() {
        Image<Integer> nothing = this.a.observe();
        assertFalse(nothing.isPresent());

        this.create(this.a, 1);
        Image<Integer> first = this.a.observe();
        assertEquals(0, first.revision());

        // The same value is another image: what depended on the first one has to look again.
        Plan plan = this.publications.newPlan();
        plan.update(first, 1);
        assertEquals(PublishResult.APPLIED, this.publish(0, plan));
        Image<Integer> second = this.a.observe();
        assertNotSame(first, second);
        assertEquals(first.life(), second.life());
        assertEquals(1, second.revision());

        plan.clear();
        plan.retire(second);
        assertEquals(PublishResult.APPLIED, this.publish(0, plan));
        Image<Integer> retired = this.a.observe();
        assertNull(retired.value());
        assertNotSame(nothing, retired);
        assertTrue(retired.isNewerThan(second));

        this.create(this.a, 1);
        assertTrue(this.a.observe().life() > first.life());
        assertTrue(this.a.observe().isNewerThan(retired));
    }

    @Test
    void severalChangesOfOneSlotArePublishedAsOne() {
        this.create(this.a, 1);
        Plan plan = this.publications.newPlan();
        Image<Integer> before = plan.require(this.a);
        plan.update(before, 2);
        assertEquals(2, plan.draft(before));
        plan.update(before, plan.draft(before) + 1);
        assertSame(before, plan.require(this.a));

        assertEquals(PublishResult.APPLIED, this.publish(0, plan));
        assertEquals(3, this.a.observe().value());
        assertEquals(1, this.a.observe().revision());
    }

    @Test
    void twoWritersThatReadWhatTheOtherChangesCannotBothCommit() {
        this.create(this.a, 0);
        this.create(this.b, 0);
        Plan first = this.addAfterReading(this.a, this.b);
        Plan second = this.addAfterReading(this.b, this.a);

        // Each holds its claim while the other looks: the old image behind a claim does not count as current.
        StepPauses.Stop stop = this.pauses.holdAt(0, StepGate.Step.ALL_CLAIMED);
        CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0), first);
        stop.awaitEntered();
        assertEquals(PublishResult.RETRY, this.publish(1, second));
        assertSame(this.b, second.conflict());

        stop.release();
        assertEquals(PublishResult.APPLIED, StepPauses.result(publishing));
        assertEquals(0, this.a.observe().value());
        assertEquals(1, this.b.observe().value());
    }

    @Test
    void stalledClaimStopsOnlyWritersOfItsSlots() {
        this.create(this.a, 1);
        this.create(this.b, 1);
        this.create(this.c, 1);
        StepPauses.Stop stop = this.pauses.holdAt(0, StepGate.Step.CLAIMED);
        CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0),
                this.addAfterReading(this.b, this.a));
        stop.awaitEntered();

        assertEquals(1, this.a.observe().value());
        Plan contender = this.addAfterReading(this.c, this.a);
        assertEquals(PublishResult.RETRY, this.publish(1, contender));
        assertSame(this.a, contender.conflict());
        for (int i = 0; i < 100; i++) {
            assertEquals(PublishResult.APPLIED, this.publish(1, this.addAfterReading(this.b, this.c)));
        }

        stop.release();
        assertEquals(PublishResult.APPLIED, StepPauses.result(publishing));
        assertEquals(2, this.a.observe().value());
        assertEquals(101, this.c.observe().value());
    }

    @Test
    void readersSeeAllChangesFromTheDecisionOnEvenBeforeTheCleanup() {
        this.create(this.a, 1);
        this.create(this.b, 1);
        Plan plan = this.publications.newPlan();
        plan.update(plan.require(this.a), 0);
        plan.update(plan.require(this.b), 2);

        StepPauses.Stop stop = this.pauses.holdAt(0, StepGate.Step.VALIDATED);
        CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0), plan);
        stop.awaitEntered();
        assertEquals(1, this.a.observe().value());
        assertEquals(1, this.b.observe().value());

        StepPauses.Stop decided = this.pauses.holdAt(0, StepGate.Step.DECIDED);
        stop.release();
        decided.awaitEntered();
        assertEquals(0, this.a.observe().value());
        assertEquals(2, this.b.observe().value());

        // Visible, but not yet something to build on.
        Plan early = this.publications.newPlan();
        early.require(this.a);
        assertFalse(early.isCurrent());

        decided.release();
        assertEquals(PublishResult.APPLIED, StepPauses.result(publishing));
        assertEquals(0, this.a.observe().value());
        assertEquals(2, this.b.observe().value());
    }

    @Test
    void failureBeforeTheDecisionGivesEveryClaimBack() {
        this.create(this.a, 1);
        this.create(this.b, 1);
        this.create(this.c, 1);
        Image<Integer> beforeA = this.a.observe();
        Image<Integer> beforeB = this.b.observe();
        Image<Integer> beforeC = this.c.observe();

        Plan plan = this.publications.newPlan();
        for (int time = 1; time <= 5; time++) {
            plan.clear();
            plan.update(beforeC, 2);
            plan.update(beforeA, 2);
            plan.update(beforeB, 2);
            if (time <= 3) {
                this.pauses.failAt(0, StepGate.Step.CLAIMED, time);
            } else {
                this.pauses.failAt(0, time == 4 ? StepGate.Step.ALL_CLAIMED : StepGate.Step.VALIDATED, 1);
            }
            assertThrows(StepPauses.InjectedFailure.class, () -> this.publish(0, plan));
            assertTrue(beforeA.isHead() && beforeB.isHead() && beforeC.isHead());
        }

        // The publisher is as good as before.
        plan.clear();
        plan.update(beforeA, 2);
        assertEquals(PublishResult.APPLIED, this.publish(0, plan));
    }

    @Test
    void conflictOnTheLastSlotGivesBackTheOnesBefore() {
        this.create(this.a, 1);
        this.create(this.b, 1);
        Plan plan = this.publications.newPlan();
        Image<Integer> beforeA = plan.require(this.a);
        plan.update(beforeA, 2);
        plan.update(plan.require(this.b), 2);
        assertEquals(PublishResult.APPLIED, this.publish(1, this.addAfterReading(this.a, this.b)));

        assertEquals(PublishResult.RETRY, this.publish(0, plan));
        assertSame(this.b, plan.conflict());
        assertTrue(beforeA.isHead());
    }

    @Test
    void staleRequiredImageFailsThePlan() {
        this.create(this.a, 1);
        this.create(this.b, 1);
        Image<Integer> old = this.a.observe();
        assertEquals(PublishResult.APPLIED, this.publish(1, this.addAfterReading(this.b, this.a)));

        Plan plan = this.publications.newPlan();
        plan.require(old);
        plan.update(plan.require(this.b), 5);
        assertEquals(PublishResult.RETRY, this.publish(0, plan));
        assertSame(this.a, plan.conflict());
        assertEquals(1, this.b.observe().value());

        // Two images of one slot in one plan can't both be current.
        plan.clear();
        plan.require(old);
        plan.update(this.a.observe(), 5);
        assertEquals(PublishResult.RETRY, this.publish(0, plan));
        assertEquals(2, this.a.observe().value());
    }

    @Test
    void requiredAbsenceFailsOnceSomethingArrives() {
        this.create(this.a, 1);
        Plan plan = this.addAfterReading(this.b, this.a);
        this.create(this.b, 1);
        Plan removal = this.publications.newPlan();
        removal.retire(removal.require(this.b));
        assertEquals(PublishResult.APPLIED, this.publish(1, removal));

        // Nothing is there again, but something was.
        assertEquals(PublishResult.RETRY, this.publish(0, plan));
        assertEquals(1, this.a.observe().value());
    }

    @Test
    void planWithoutChangesReadsSlotsAsOfOneMoment() {
        this.create(this.a, 1);
        this.create(this.b, 1);
        Plan snapshot = this.publications.newPlan();
        snapshot.require(this.a);
        Plan transfer = this.publications.newPlan();
        transfer.update(transfer.require(this.a), 0);
        transfer.update(transfer.require(this.b), 2);
        assertEquals(PublishResult.APPLIED, this.publish(1, transfer));
        snapshot.require(this.b);
        assertEquals(PublishResult.RETRY, this.publish(0, snapshot));

        snapshot.clear();
        assertEquals(2, snapshot.require(this.a).value() + snapshot.require(this.b).value());
        assertEquals(PublishResult.APPLIED, this.publish(0, snapshot));
    }

    @Test
    void forgottenSlotFailsOldPlansAndMakesRoomForAnother() {
        Plan oldReader = this.publications.newPlan();
        oldReader.require(this.b);
        Plan oldWriter = this.publications.newPlan();
        oldWriter.create(oldWriter.require(this.b), 1);
        assertTrue(this.publications.slots().forget(this.b));
        assertFalse(this.publications.slots().forget(this.b));

        Slot<Integer> next = this.slot(0);
        assertNotSame(this.b, next);
        assertSame(next, this.slot(0));
        this.create(next, 7);
        assertEquals(PublishResult.RETRY, this.publish(0, oldReader));
        assertEquals(PublishResult.RETRY, this.publish(0, oldWriter));
        assertFalse(this.publications.slots().forget(next));
        assertEquals(7, next.observe().value());
    }

    /** What comes back to a key has a slot and a life of its own, also for those who never held the key. */
    @Test
    void aKeyThatIsUsedAgainBeginsAnotherLife() {
        Slots slots = this.publications.slots();
        Slot<Integer> old = slots.slot(-1, COUNT, -1, Long.MIN_VALUE);
        this.create(old, 1);
        Image<Integer> first = old.observe();
        Plan stale = this.publications.newPlan();
        stale.update(stale.require(old), 2);

        Plan end = this.publications.newPlan();
        end.retire(end.require(old));
        assertEquals(PublishResult.APPLIED, this.publish(0, end));
        assertSame(old, slots.slot(-1, COUNT, -1, Long.MIN_VALUE));
        assertTrue(slots.forget(old));

        Slot<Integer> next = slots.slot(-1, COUNT, -1, Long.MIN_VALUE);
        assertNotSame(old, next);
        assertEquals(old.key(), next.key());
        this.create(next, 3);
        assertTrue(next.observe().life() > first.life());
        assertEquals(PublishResult.RETRY, this.publish(1, stale));
        assertEquals(3, next.observe().value());
    }

    @Test
    void largeDraftCanBeAbandonedBeforePublication() {
        Publications state = new Publications(1, 32, 32);
        Plan draft = state.newPlan();
        for (int i = 0; i < 32; i++) {
            draft.require(state.slots().slot(new SlotKey<>(0, COUNT, i)));
        }
        draft.clear();
        for (int i = 0; i < 32; i++) {
            draft.create(draft.require(state.slots().slot(new SlotKey<>(0, COUNT, i))), i);
        }
        draft.clear();

        Slot<Integer> first = state.slots().slot(new SlotKey<>(0, COUNT, 0));
        assertNull(draft.draft(draft.require(first)));
        draft.create(draft.require(first), 42);
        assertEquals(PublishResult.APPLIED, state.publisher(0).publish(draft));
        assertEquals(42, first.observe().value());
    }

    @Test
    void planIsBoundedAndUsedOnce() {
        Plan plan = this.publications.newPlan();
        for (int i = 0; i < 8; i++) {
            plan.require(this.slot(i));
        }
        assertThrows(IllegalStateException.class, () -> plan.require(this.slot(8)));
        for (int i = 0; i < 4; i++) {
            plan.create(plan.require(this.slot(i)), i);
        }
        assertThrows(IllegalStateException.class, () -> plan.create(plan.require(this.slot(4)), 4));
        assertThrows(IllegalStateException.class, () -> plan.update(plan.require(this.slot(5)), 5));

        assertEquals(PublishResult.APPLIED, this.publish(0, plan));
        assertThrows(IllegalStateException.class, () -> this.publish(0, plan));
        assertThrows(IllegalStateException.class, () -> plan.require(this.a));
        plan.clear();
        assertEquals(3, plan.require(this.slot(3)).value());
    }

    @Test
    void anotherServersStateIsRefused() {
        this.create(this.a, 1);
        Plan old = this.addAfterReading(this.b, this.a);
        Publications next = new Publications(1, 4, 8);
        assertThrows(IllegalArgumentException.class, () -> next.publisher(0).publish(old));
        assertThrows(IllegalArgumentException.class, () -> next.slots().forget(this.b));

        // The same key, also where the plan knows its own server's slot already.
        Plan plan = next.newPlan();
        assertThrows(IllegalArgumentException.class, () -> plan.require(this.a));
        assertThrows(IllegalArgumentException.class, () -> plan.update(this.a.observe(), 2));
        plan.require(next.slots().slot(this.a.key()));
        assertThrows(IllegalArgumentException.class, () -> plan.require(this.a));
        assertThrows(IllegalArgumentException.class, () -> plan.draft(this.a.observe()));
        assertEquals(PublishResult.APPLIED, next.publisher(0).publish(plan));

        // Refusing it has not used it up.
        assertEquals(PublishResult.APPLIED, this.publish(0, old));
    }

    @Test
    void kindsNeedDifferentOrders() {
        Kind<Integer> twin = Kind.inMemory(1, "twin");
        SlotKey<Integer> key = new SlotKey<>(0, twin, 0);
        assertThrows(IllegalStateException.class, () -> key.compareTo(this.a.key()));
    }
}
