package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Slot;
import org.jspecify.annotations.Nullable;

/**
 * One strike on its way from the host to the attacker's turn and back. The host ends it exactly once, when it takes it
 * out of {@link AttackerTurn#open}. What the turn publishes after that goes nowhere.
 *
 * @param life       the life of the slot's strike
 * @param openedTick when it came, in {@link PublishedCombat}'s count
 * @param host       the host's alone
 */
record OpenStrike(Slot<Strike> slot, long life, OpenTarget target, long openedTick, CombatGate gate, StrikeHost host) {
    /** Grows with the clicks of the level. */
    long number() {
        return this.slot.key().low();
    }

    /** Any thread. Null until a turn has decided it. */
    @Nullable Blow blow() {
        Strike strike = this.slot.observe().value();
        return strike == null ? null : strike.blow();
    }
}
