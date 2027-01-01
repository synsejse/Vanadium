package com.synsenetwork.vanadium.publication;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class SaveCutsTest {
    private static final Kind<Integer> COUNT = Kind.saved(1, "count");
    private static final Kind<Integer> INDEX = Kind.inMemory(2, "index");

    private final StepPauses pauses = new StepPauses();
    private final Publications publications = new Publications(3, 4, 8, this.pauses);
    private final SaveCuts saves = this.publications.saves();
    private final AtomicInteger drained = new AtomicInteger();

    private static SlotKey<Integer> key(long position) {
        return new SlotKey<>(0, COUNT, position);
    }

    private Slot<Integer> slot(long position) {
        return this.publications.slots().slot(key(position));
    }

    private Plan set(long position, int value) {
        Plan plan = this.publications.newPlan();
        Image<Integer> before = plan.require(this.slot(position));
        if (before.isPresent()) {
            plan.update(before, value);
        } else {
            plan.create(before, value);
        }
        return plan;
    }

    private void apply(int publisher, Plan plan) {
        assertEquals(PublishResult.APPLIED, this.publications.publisher(publisher).publish(plan));
    }

    private SaveCuts.Cut begin() {
        return this.saves.begin(0, _ -> this.drained.incrementAndGet());
    }

    private SaveCuts.Cut sealed() {
        SaveCuts.Cut cut = this.begin();
        assertTrue(cut.isDrained());
        cut.seal();
        return cut;
    }

    @Test
    void latestVersionOfAKeyWinsAcrossPublishersAndDeletionsCount() {
        this.apply(2, this.set(1, 10));
        this.apply(0, this.set(1, 11));
        this.apply(1, this.set(1, 12));
        this.apply(0, this.set(2, 20));
        Plan index = this.publications.newPlan();
        index.create(index.require(this.publications.slots().slot(new SlotKey<>(0, INDEX, 1))), 1);
        this.apply(0, index);

        SaveCuts.Cut cut = this.saves.begin(1234, _ -> this.drained.incrementAndGet());
        assertEquals(1, this.drained.get());
        assertEquals(1234, cut.gameTime());
        cut.seal();
        assertEquals(2, cut.changes().size());
        assertEquals(12, cut.image(key(1)).value());
        cut.finish(Set.of());

        // Removed by one publisher, its slot forgotten, and put there again by another.
        Plan removal = this.publications.newPlan();
        removal.retire(removal.require(this.slot(1)));
        removal.retire(removal.require(this.slot(2)));
        this.apply(1, removal);
        assertTrue(this.publications.slots().forget(this.slot(1)));
        this.apply(0, this.set(1, 13));

        cut = this.sealed();
        assertEquals(2, cut.changes().size());
        assertEquals(13, cut.image(key(1)).value());
        assertNull(cut.image(key(2)));
        assertTrue(cut.changes().stream().anyMatch(image -> image.slot().key().equals(key(2)) && !image.isPresent()));
        cut.finish(Set.of());

        cut = this.sealed();
        assertTrue(cut.changes().isEmpty());
        assertEquals(1, cut.world().size());
        cut.finish(Set.of());
    }

    @Test
    void manyKeysFitOneGeneration() {
        for (int i = -500; i < 500; i++) {
            this.apply(0, this.set(i, i));
            this.apply(0, this.set(i, 2 * i));
        }
        SaveCuts.Cut cut = this.sealed();
        assertEquals(1000, cut.changes().size());
        for (int i = -500; i < 500; i++) {
            assertEquals(2 * i, cut.image(key(i)).value());
        }
        cut.finish(Set.of());
    }

    @Test
    void publisherThatAnnouncesAnOldGenerationLateAborts() {
        StepPauses.Stop stop = this.pauses.holdAt(0, StepGate.Step.ALL_CLAIMED);
        Plan plan = this.set(1, 10);
        CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0), plan);
        stop.awaitEntered();

        // It knows the old generation and has announced nothing, so the cut does not see it.
        SaveCuts.Cut cut = this.sealed();
        assertTrue(cut.changes().isEmpty());

        stop.release();
        assertEquals(PublishResult.RETRY, StepPauses.result(publishing));
        assertNull(plan.conflict());
        assertFalse(this.slot(1).observe().isPresent());
        assertEquals(1, this.drained.get());
        cut.finish(Set.of());

        this.apply(0, this.set(1, 10));
        cut = this.sealed();
        assertEquals(10, cut.image(key(1)).value());
    }

    @Test
    void publisherThatWithdrawsWhileACutBeginsDoesNotDrainItEarly() {
        StepPauses.Stop validated = this.pauses.holdAt(0, StepGate.Step.VALIDATED);
        CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0),
                this.set(1, 10));
        validated.awaitEntered();
        StepPauses.Stop ended = this.pauses.holdAt(StepGate.CUT, StepGate.Step.GENERATION_ENDED);
        CompletableFuture<SaveCuts.Cut> beginning = StepPauses.runAsync(this::begin);
        ended.awaitEntered();

        // The last one of the old generation goes before the cut waits for it, and another one commits meanwhile.
        validated.release();
        assertEquals(PublishResult.APPLIED, StepPauses.result(publishing));
        assertEquals(0, this.drained.get());
        this.apply(1, this.set(2, 20));

        ended.release();
        SaveCuts.Cut cut = StepPauses.result(beginning);
        assertEquals(1, this.drained.get());
        cut.seal();
        assertEquals(1, cut.changes().size());
        assertEquals(10, cut.image(key(1)).value());
        cut.finish(Set.of());

        cut = this.sealed();
        assertEquals(1, cut.changes().size());
        assertEquals(20, cut.image(key(2)).value());
    }

    @Test
    void finishedCutCannotBeUsedAgain() {
        this.apply(0, this.set(1, 10));
        SaveCuts.Cut old = this.sealed();
        assertThrows(IllegalStateException.class, old::seal);
        old.finish(Set.of());

        this.apply(0, this.set(1, 11));
        SaveCuts.Cut next = this.begin();
        assertThrows(IllegalStateException.class, old::seal);
        assertThrows(IllegalStateException.class, () -> old.finish(Set.of()));
        next.seal();
        assertThrows(IllegalStateException.class, old::world);
        assertThrows(IllegalStateException.class, () -> old.finish(Set.of()));
        assertEquals(1, next.changes().size());
        assertEquals(11, next.image(key(1)).value());
        next.finish(Set.of());
    }

    @Test
    void sealingLetsGoOfThePublishersImages() {
        this.apply(0, this.set(1, 10));
        this.apply(1, this.set(2, 20));
        SaveCuts.Cut cut = this.begin();
        // One of them goes on into the next generation before the cut is sealed, the other one is idle.
        this.apply(0, this.set(1, 11));
        cut.seal();
        assertEquals(2, cut.changes().size());

        for (int publisher = 0; publisher < 2; publisher++) {
            DirtyTable table = this.publications.publisher(publisher).sealed(cut.generation());
            assertFalse(table.reserve(1));
            table.forEach(image -> fail(image + " is still held"));
        }
        cut.finish(Set.of());
        cut = this.sealed();
        assertEquals(11, cut.image(key(1)).value());
        assertEquals(1, cut.changes().size());
    }

    @Test
    void cutWaitsForAValidatedPublisherWhileOthersGoOn() {
        for (StepGate.Step step : new StepGate.Step[] {StepGate.Step.VALIDATED, StepGate.Step.DECIDED,
                StepGate.Step.RECORDED}) {
            int drainedBefore = this.drained.get();
            StepPauses.Stop stop = this.pauses.holdAt(0, step);
            CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0),
                    this.set(1, step.ordinal()));
            stop.awaitEntered();

            SaveCuts.Cut cut = this.begin();
            for (int i = 0; i < 100; i++) {
                this.apply(1, this.set(2, 1000 * step.ordinal() + i));
            }
            assertFalse(cut.isDrained());
            assertThrows(IllegalStateException.class, cut::seal);
            assertThrows(IllegalStateException.class, this::begin);

            stop.release();
            assertEquals(PublishResult.APPLIED, StepPauses.result(publishing));
            assertTrue(cut.isDrained());
            assertEquals(drainedBefore + 1, this.drained.get());
            cut.seal();
            assertEquals(1, cut.changes().size());
            assertEquals(step.ordinal(), cut.image(key(1)).value());
            cut.finish(Set.of());

            cut = this.sealed();
            assertEquals(1000 * step.ordinal() + 99, cut.image(key(2)).value());
            assertEquals(1, cut.changes().size());
            cut.finish(Set.of());
        }
    }

    @Test
    void failedWritesComeAgainUnlessSomethingNewerReplacedThem() {
        this.apply(0, this.set(1, 10));
        this.apply(0, this.set(2, 20));
        this.apply(0, this.set(3, 30));
        SaveCuts.Cut cut = this.sealed();
        this.apply(1, this.set(2, 21));
        SaveCuts.Cut first = cut;
        assertEquals(20, first.image(key(2)).value());
        assertThrows(IllegalArgumentException.class, () -> first.finish(Set.of(key(4))));
        first.finish(Set.of(key(1), key(2)));
        assertThrows(IllegalStateException.class, first::changes);

        cut = this.sealed();
        assertEquals(2, cut.changes().size());
        assertEquals(10, cut.image(key(1)).value());
        assertEquals(21, cut.image(key(2)).value());
        assertEquals(30, cut.image(key(3)).value());
    }

    @Test
    void failureAfterTheDecisionStopsPublishingAndSaving() {
        this.pauses.failAt(0, StepGate.Step.DECIDED, 1);
        assertThrows(StepPauses.InjectedFailure.class,
                () -> this.publications.publisher(0).publish(this.set(1, 10)));

        // Others may have seen it, so it stays, but no save can claim to have it.
        assertEquals(10, this.slot(1).observe().value());
        assertSame(this.slot(1).observe(), this.slot(1).head());
        assertThrows(IllegalStateException.class, () -> this.publications.publisher(1).publish(this.set(2, 20)));
        assertThrows(IllegalStateException.class, this::begin);
    }

    @Test
    void failureOfAPublisherThatACutWaitsForFailsTheCut() {
        StepPauses.Stop stop = this.pauses.holdAt(0, StepGate.Step.VALIDATED);
        CompletableFuture<PublishResult> publishing = StepPauses.publishAsync(this.publications.publisher(0),
                this.set(1, 10));
        stop.awaitEntered();
        SaveCuts.Cut cut = this.begin();
        this.pauses.failAt(0, StepGate.Step.DECIDED, 1);
        stop.release();

        assertThrows(AssertionError.class, () -> StepPauses.result(publishing));
        assertTrue(cut.isDrained());
        assertThrows(IllegalStateException.class, cut::seal);
    }

    /** Whoever moves items between two slots keeps their sum, in memory and at every cut. */
    @Test
    void everyCutConservesWhatIsMovedMeanwhile() {
        int movers = 4;
        int slots = 6;
        int moves = 5_000;
        int total = slots * 100;
        Publications publications = new Publications(movers, slots, slots);
        Plan initial = publications.newPlan();
        for (int i = 0; i < slots; i++) {
            initial.create(initial.require(publications.slots().slot(key(i))), 100);
        }
        assertEquals(PublishResult.APPLIED, publications.publisher(0).publish(initial));

        AtomicInteger moving = new AtomicInteger(movers);
        Threads.runTogether(movers + 1, Duration.ofSeconds(60), thread -> {
            if (thread == movers) {
                do {
                    this.checkCut(publications, slots, total);
                } while (moving.get() > 0);
                this.checkCut(publications, slots, total);
                return;
            }

            try {
                this.move(publications, thread, slots, moves);
            } finally {
                moving.decrementAndGet();
            }
        });

        Plan snapshot = publications.newPlan();
        int sum = 0;
        for (int i = 0; i < slots; i++) {
            sum += snapshot.require(publications.slots().slot(key(i))).value();
        }
        assertTrue(snapshot.isCurrent());
        assertEquals(total, sum);
    }

    private void move(Publications publications, int mover, int slots, int moves) {
        Random random = new Random(mover);
        Plan plan = publications.newPlan();
        int done = 0;
        while (done < moves) {
            int from = random.nextInt(slots);
            int to = (from + 1 + random.nextInt(slots - 1)) % slots;
            plan.clear();
            Image<Integer> source = plan.require(publications.slots().slot(key(from)));
            Image<Integer> target = plan.require(publications.slots().slot(key(to)));
            int amount = Math.min(source.value(), 1 + random.nextInt(5));
            plan.update(source, source.value() - amount);
            plan.update(target, target.value() + amount);
            if (publications.publisher(mover).publish(plan) == PublishResult.APPLIED) {
                done++;
            }
        }
    }

    private void checkCut(Publications publications, int slots, int total) {
        SaveCuts.Cut cut = publications.saves().begin(0, _ -> {
        });
        Threads.await(cut::isDrained, "the cut was not drained");
        cut.seal();
        int sum = 0;
        for (int i = 0; i < slots; i++) {
            sum += cut.image(key(i)).value();
        }
        assertEquals(total, sum);
        cut.finish(Set.of());
    }
}
