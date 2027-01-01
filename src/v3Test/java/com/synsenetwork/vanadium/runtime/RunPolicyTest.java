package com.synsenetwork.vanadium.runtime;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
final class RunPolicyTest {
    private static final Kind<Integer> NUMBER = Kind.saved(2, "number");
    private static final long SLOT_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final int WORKERS = 2;

    private final Publications publications = new Publications(WORKERS + 1, 4, 8);
    private final TurnClock clock = new TurnClock(0, SLOT_NANOS);
    private final RunPolicy policy = new RunPolicy(this.publications, this.publications.publisher(WORKERS), this.clock);
    private final TurnPool turns = new TurnPool(WORKERS, 64, 1, (_, _) -> {
    });

    @AfterEach
    void closePool() {
        this.turns.close();
    }

    /** A plan to put something at a key of its own, if turns run. */
    private Plan plan(long key) {
        Plan plan = this.publications.newPlan();
        assertTrue(this.policy.require(plan));
        plan.create(plan.require(this.publications.slots().slot(new SlotKey<>(0, NUMBER, key))), 1);
        return plan;
    }

    private PublishResult publish(Plan plan) {
        return this.publications.publisher(0).publish(plan);
    }

    @Test
    void turnsAreHeldUntilTheFirstSync() {
        assertFalse(this.policy.require(this.publications.newPlan()));
        assertTrue(this.clock.isFrozen());

        this.policy.sync(this.turns, false, SLOT_NANOS);
        assertFalse(this.clock.isFrozen());
        assertEquals(PublishResult.APPLIED, this.publish(this.plan(1)));
    }

    @Test
    void anUnchangedPolicyKeepsPlansValid() {
        this.policy.sync(this.turns, false, SLOT_NANOS);
        Plan plan = this.plan(1);
        this.policy.sync(this.turns, false, SLOT_NANOS);
        assertEquals(PublishResult.APPLIED, this.publish(plan));
    }

    @Test
    void plansFromBeforeAFreezeFailDuringAndAfterIt() {
        this.policy.sync(this.turns, false, SLOT_NANOS);
        Plan during = this.plan(1);
        Plan after = this.plan(2);

        this.policy.sync(this.turns, true, SLOT_NANOS);
        assertTrue(this.clock.isFrozen());
        assertFalse(this.policy.require(this.publications.newPlan()));
        assertEquals(PublishResult.RETRY, this.publish(during));

        this.policy.sync(this.turns, false, SLOT_NANOS);
        assertEquals(PublishResult.RETRY, this.publish(after));
        assertEquals(PublishResult.APPLIED, this.publish(this.plan(3)));
    }

    @Test
    void plansFromBeforeAnotherRateFail() {
        this.policy.sync(this.turns, false, SLOT_NANOS);
        Plan plan = this.plan(1);
        this.policy.sync(this.turns, false, SLOT_NANOS / 2);
        assertEquals(PublishResult.RETRY, this.publish(plan));
        assertEquals(PublishResult.APPLIED, this.publish(this.plan(2)));
    }

    /** They wait for times of the old clock, or for none at all. */
    @Test
    void ownersAreSignalledWhenTurnsGoOn() throws InterruptedException {
        Semaphore ran = new Semaphore(0);
        TurnHandle handle = Objects.requireNonNull(
                this.turns.admit(TurnPriority.ORDINARY, 0, (_, _) -> ran.release()));
        this.policy.sync(this.turns, false, SLOT_NANOS);
        assertTrue(ran.tryAcquire(30, TimeUnit.SECONDS), "no signal at the start");

        this.policy.sync(this.turns, true, SLOT_NANOS);
        this.policy.sync(this.turns, false, SLOT_NANOS);
        assertTrue(ran.tryAcquire(30, TimeUnit.SECONDS), "no signal after the freeze");
        handle.retire();
    }

    @Test
    void nothingRunsAfterTheStop() {
        this.policy.sync(this.turns, false, SLOT_NANOS);
        Plan plan = this.plan(1);
        this.policy.stop();
        assertEquals(PublishResult.RETRY, this.publish(plan));

        this.policy.sync(this.turns, false, SLOT_NANOS);
        assertFalse(this.policy.require(this.publications.newPlan()));
        assertTrue(this.clock.isFrozen());
    }
}
