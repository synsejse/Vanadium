package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * One player's strikes in one level. A turn decides them in the order of the clicks, each with a plan of its own, from
 * published state alone. Two attackers of one target meet in its slot, where the later one decides again.
 * {@link PublishedCombat} gives it strikes and ends them.
 */
final class AttackerTurn implements Turn {
    /** Strikes that are open, and likewise those that no turn has looked at, at a time. Chosen, not measured. */
    static final int MAX_OPEN = 16;

    final UUID id;
    final Slot<Attacker> slot;

    private final Publications publications;
    private final LongAdder decided;
    private final LongAdder retried;

    /** The turn's. */
    private final Plan plan;

    private final Queue<OpenStrike> inbox = new ConcurrentLinkedQueue<>();

    /** At least as many as are in {@link #inbox}. Only the host adds to it. */
    private final AtomicInteger queued = new AtomicInteger();

    /** The rest is the host's. */
    private @Nullable TurnHandle handle;

    /** The life of the published attacker, and what was published in their hand last. */
    long life;
    Weapon weapon;

    /** What hasn't ended, oldest first. */
    final ArrayDeque<OpenStrike> open = new ArrayDeque<>();

    /**
     * @param decided counts published blows
     * @param retried counts attempts that failed
     */
    AttackerTurn(UUID id, Slot<Attacker> slot, Weapon weapon, Publications publications, LongAdder decided,
                 LongAdder retried) {
        this.id = id;
        this.slot = slot;
        this.weapon = weapon;
        this.publications = publications;
        this.decided = decided;
        this.retried = retried;
        this.plan = publications.newPlan();
    }

    /** Host, once, before the first strike. */
    void begin(TurnHandle handle, long life) {
        this.handle = handle;
        this.life = life;
    }

    /** Host. A turn that is stuck can hold as many strikes that have ended meanwhile. */
    boolean hasRoom() {
        return this.open.size() < MAX_OPEN && this.queued.get() < MAX_OPEN;
    }

    /** Host. Whether any open strike is on this entity. */
    boolean hasOpenOn(UUID target) {
        for (OpenStrike strike : this.open) {
            if (strike.target().id.equals(target)) {
                return true;
            }
        }
        return false;
    }

    /** Host, if there {@linkplain #hasRoom is room}. */
    void submit(OpenStrike strike) {
        this.open.add(strike);
        this.queued.incrementAndGet();
        this.inbox.add(strike);
        Objects.requireNonNull(this.handle).signal();
    }

    /** Host. No turn begins after this. */
    void endTurns() {
        Objects.requireNonNull(this.handle).retire();
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        // A click arriving during this turn signals the next one.
        for (int remaining = this.queued.get(); remaining > 0; remaining--) {
            OpenStrike strike = this.inbox.peek();
            if (strike == null) {
                return;
            }
            boolean settled = this.decide(strike, worker);
            // Lets go of the images.
            this.plan.clear();
            if (!settled) {
                this.retried.increment();
                handle.signal();
                return;
            }

            this.inbox.remove();
            this.queued.decrementAndGet();
        }
    }

    /** One attempt. False if nothing was published and it has to be made again. */
    private boolean decide(OpenStrike open, int worker) {
        this.plan.clear();
        Image<Strike> strikeImage = this.plan.require(open.slot());
        Image<Attacker> attackerImage = this.plan.require(this.slot);
        Image<Target> targetImage = this.plan.require(open.target().slot);
        Strike strike = strikeImage.value();
        Attacker attacker = attackerImage.value();
        Target target = targetImage.value();
        if (strike == null || attacker == null || target == null || attackerImage.life() != this.life
                || targetImage.life() != open.target().life || strikeImage.life() != open.life()) {
            // The host has ended the strike, and nobody brings these back.
            return true;
        }

        Blow blow = MeleeRules.decide(strike.swing(), attacker, target, targetImage.revision());
        this.plan.update(strikeImage, strike.decided(blow));
        if (blow.hurts()) {
            this.plan.update(targetImage, blow.after());
            if (blow.sprintHit()) {
                this.plan.update(attackerImage, attacker.withSprintSpent());
            }
        }
        open.gate().decided(this.id, open.target().id);

        if (this.publications.publisher(worker).publish(this.plan) == PublishResult.RETRY) {
            return false;
        }
        this.decided.increment();
        return true;
    }

    @Override
    public String toString() {
        return "attacks of " + this.id;
    }
}
