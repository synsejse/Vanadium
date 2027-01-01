package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;

/**
 * The published attackers and targets of one level's strikes, and the order in which the live ones get the blows: an
 * attacker's in that of their clicks, a target's in that of its revisions, and otherwise the earlier click first, which
 * says who wins when two players would kill each other. Knows nothing of a live world, so that tests need none. Host,
 * except {@link #progress}.
 *
 * <p>A strike ends here once, when it is taken from its attacker's open ones, and only then can it reach the live
 * target. It waits for no turn: one that is late is vanilla's, and what its turn publishes afterwards is left behind
 * with the published target, which nobody uses any more.
 */
final class PublishedCombat implements AutoCloseable {
    /** After so many calls of {@link #settle} vanilla works a strike out. A turn has two whole ticks. */
    static final int MAX_OPEN_TICKS = 3;

    /** A turn decides a strike in one publication, so more of them rarely meet another. Nobody waits for one. */
    private static final int ATTEMPTS = 4;

    /** For attackers who have an open strike. */
    private static final Comparator<AttackerTurn> BY_CLICK =
            Comparator.comparingLong(attacker -> attacker.open.getFirst().number());

    /** Something published that could not be taken away yet. */
    private record Retirement(Slot<?> slot, long life) {
    }

    private final int dimension;
    private final Publications publications;
    private final Slots slots;
    private final Publisher publisher;
    private final TurnPool turns;
    private final Plan plan;

    private final Map<UUID, AttackerTurn> attackers = new HashMap<>();

    /** Those with open strikes. */
    private final Set<AttackerTurn> busy = new LinkedHashSet<>();

    /** Those with open strikes, by entity. */
    private final Map<UUID, OpenTarget> targets = new HashMap<>();

    private final ArrayDeque<Retirement> unretired = new ArrayDeque<>();

    /** Of the strikes that come from now on. */
    private CombatGate gate = CombatGate.OPEN;

    private long ticks;
    private long lastNumber;
    private boolean closed;

    private final LongAdder submitted = new LongAdder();
    private final LongAdder decided = new LongAdder();
    private final LongAdder retried = new LongAdder();
    private final LongAdder landed = new LongAdder();
    private final LongAdder handedOver = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private final LongAdder dropped = new LongAdder();

    PublishedCombat(int dimension, Publications publications, Publisher publisher, TurnPool turns) {
        this.dimension = dimension;
        this.publications = publications;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.turns = turns;
        this.plan = publications.newPlan();
    }

    /** For tests: every strike from now on passes this gate. */
    void setGate(CombatGate gate) {
        this.gate = gate;
    }

    /** Gives a player turns. Null if the pool has no room, or what an earlier life left is still being changed. */
    @Nullable AttackerTurn join(UUID id, Weapon weapon) {
        if (this.attackers.containsKey(id)) {
            throw new IllegalStateException(id + " attacks already");
        }

        AttackerTurn attacker = new AttackerTurn(id, this.slots.slot(Attacker.key(this.dimension, id)), weapon,
                this.publications, this.decided, this.retried);
        int home = Math.floorMod(id.hashCode(), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.PLAYER, home, attacker);
        if (handle == null) {
            this.slots.forget(attacker.slot);
            return null;
        }
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            this.plan.create(this.plan.require(attacker.slot), new Attacker(weapon, false));
            if (this.publish()) {
                attacker.begin(handle, attacker.slot.observe().life());
                this.attackers.put(id, attacker);
                return attacker;
            }
        }
        handle.retire();
        this.slots.forget(attacker.slot);
        return null;
    }

    /**
     * Opens a strike. False if vanilla has to do it, after this attacker's open ones: there are too many of those, they
     * were made with another weapon, or the published target is wrong or contested.
     *
     * @param target as it is now. If others have open strikes on it, this one is decided on top of them
     */
    boolean submit(AttackerTurn attacker, Weapon weapon, UUID targetId, Target target, Swing swing, StrikeHost host) {
        OpenTarget known = this.targets.get(targetId);
        boolean sameWeapon = attacker.open.isEmpty() || weapon.equals(attacker.weapon);
        if (this.closed || !attacker.hasRoom() || !sameWeapon || known != null && known.broken) {
            return false;
        }

        OpenTarget struck = known != null ? known
                : new OpenTarget(targetId, this.slots.slot(Target.key(this.dimension, targetId)));
        Slot<Strike> slot = this.slots.slot(Strike.key(this.dimension, ++this.lastNumber));
        if (!this.publishStrike(attacker, weapon, struck.slot, known == null ? target : null, slot, swing)) {
            // Keeps the target's if something is there.
            this.slots.forget(slot);
            this.slots.forget(struck.slot);
            return false;
        }

        attacker.weapon = weapon;
        if (known == null) {
            struck.life = struck.slot.observe().life();
            this.targets.put(targetId, struck);
        }
        struck.open++;
        this.busy.add(attacker);
        this.submitted.increment();
        attacker.submit(new OpenStrike(slot, slot.observe().life(), struck, this.ticks, this.gate, host));
        return true;
    }

    /** @param target what to publish, or null if the target is */
    private boolean publishStrike(AttackerTurn attacker, Weapon weapon, Slot<Target> targetSlot,
                                  @Nullable Target target, Slot<Strike> slot, Swing swing) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            // While strikes are open only the turns know whether they have ended the sprint.
            if (attacker.open.isEmpty()) {
                Attacker fresh = new Attacker(weapon, false);
                Image<Attacker> image = this.plan.require(attacker.slot);
                if (!fresh.equals(image.value())) {
                    this.plan.update(image, fresh);
                }
            }
            if (target != null) {
                // In place of one that could not be taken away yet.
                this.plan.create(this.plan.require(targetSlot), target);
            }
            this.plan.create(this.plan.require(slot), new Strike(swing, null));
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    /** Ends the strikes that are decided, in an order in which that was published, and those that took too long. */
    void settle() {
        this.ticks++;
        this.retryRetirements();
        this.endDue();

        for (AttackerTurn attacker : this.busyByClick()) {
            OpenStrike strike;
            while ((strike = attacker.open.peek()) != null
                    && this.ticks - strike.openedTick() >= MAX_OPEN_TICKS) {
                attacker.open.remove();
                this.end(strike);
            }
        }
        // Those had others waiting behind them.
        this.endDue();
    }

    private void endDue() {
        boolean progressed;
        do {
            progressed = false;
            // One of each at a time: another player's click can have come before the attacker's next one.
            for (AttackerTurn attacker : this.busyByClick()) {
                OpenStrike strike = attacker.open.peek();
                if (strike != null && isDue(strike)) {
                    attacker.open.remove();
                    this.end(strike);
                    progressed = true;
                }
            }
        } while (progressed);
    }

    /** Those who still have open strikes, by the oldest one. A copy, as the end of a strike can end others. */
    private List<AttackerTurn> busyByClick() {
        this.busy.removeIf(attacker -> attacker.open.isEmpty());
        if (this.busy.isEmpty()) {
            return List.of();
        }
        List<AttackerTurn> ordered = new ArrayList<>(this.busy);
        ordered.sort(BY_CLICK);
        return ordered;
    }

    /** Whether the live target has had all changes that the blow was decided on top of, or none of that matters. */
    private static boolean isDue(OpenStrike strike) {
        Blow blow = strike.blow();
        return strike.target().broken || blow != null && blow.revision() == strike.target().revision;
    }

    /** Ends all open strikes of a player now, decided or not. Before anything of theirs that depends on them. */
    void settleAll(AttackerTurn attacker) {
        OpenStrike strike;
        // One at a time: a strike can have consequences that end the others, such as a command that moves the player.
        while ((strike = attacker.open.poll()) != null) {
            this.end(strike);
        }
        this.busy.remove(attacker);
    }

    /** Ends all open strikes on a target now, decided or not, and what their attackers did before them. */
    void settleAgainst(UUID targetId) {
        for (AttackerTurn attacker : this.busyByClick()) {
            while (attacker.hasOpenOn(targetId)) {
                this.end(attacker.open.remove());
            }
        }
    }

    /** The only place where a strike reaches the live target. It is no longer among the open ones. */
    private void end(OpenStrike strike) {
        StrikeHost host = strike.host();
        OpenTarget target = strike.target();
        Blow blow = strike.blow();
        boolean isNext = blow != null && !target.broken && blow.revision() == target.revision;

        if (!host.isPossible()) {
            this.refused.increment();
            // A turn may still publish a blow that never happens.
            target.broken |= blow == null || blow.hurts();
        } else if (isNext && blow.isFor(host.weapon(), host.target(), host.targetTick())) {
            host.land(blow);
            this.landed.increment();
            if (blow.hurts()) {
                target.revision++;
            }
            // Another mod can have changed the damage or prevented it.
            Target live = host.target();
            target.broken |= blow.after().health() > 0.0F && (live == null || !blow.after().isLike(live));
        } else {
            target.broken = true;
            host.land(null);
            this.handedOver.increment();
        }
        this.release(strike);
    }

    private void release(OpenStrike strike) {
        OpenTarget target = strike.target();
        this.retire(strike.slot(), strike.life());
        target.open--;
        if (target.open == 0) {
            this.targets.remove(target.id);
            this.retire(target.slot, target.life);
        }
    }

    /** Ends the turns of a player who left the level. What is open doesn't happen. */
    void leave(AttackerTurn attacker) {
        attacker.endTurns();
        this.attackers.remove(attacker.id);
        this.busy.remove(attacker);
        OpenStrike strike;
        while ((strike = attacker.open.poll()) != null) {
            strike.target().broken = true;
            this.dropped.increment();
            this.release(strike);
        }
        this.retire(attacker.slot, attacker.life);
    }

    /**
     * Ends what is decided, and drops the rest. What is published goes with the server, whose publisher may be of no
     * use any more. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        try {
            this.endDue();
        } finally {
            for (AttackerTurn attacker : List.copyOf(this.attackers.values())) {
                this.leave(attacker);
            }
            this.unretired.clear();
        }
    }

    /** Any thread. */
    CombatProgress progress() {
        return new CombatProgress(this.submitted.sum(), this.decided.sum(), this.retried.sum(), this.landed.sum(),
                this.handedOver.sum(), this.refused.sum(), this.dropped.sum());
    }

    /** Leaves nothing in the slot, and drops it, now or in a later tick. */
    private void retire(Slot<?> slot, long life) {
        Retirement retirement = new Retirement(slot, life);
        if (!this.closed && !this.tryRetire(retirement)) {
            this.unretired.add(retirement);
        }
    }

    private void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            Retirement retirement = this.unretired.remove();
            if (!this.tryRetire(retirement)) {
                this.unretired.add(retirement);
            }
        }
    }

    private boolean tryRetire(Retirement retirement) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<?> image = this.plan.require(retirement.slot());
            if (!image.isPresent() || image.life() != retirement.life()) {
                // Somebody of a later life is there.
                this.plan.clear();
                return true;
            }
            this.plan.retire(image);
            if (this.publish()) {
                this.slots.forget(retirement.slot());
                return true;
            }
        }
        return false;
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        this.plan.clear();
        return applied;
    }
}
