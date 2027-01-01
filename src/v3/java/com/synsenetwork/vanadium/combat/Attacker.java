package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;

import java.util.UUID;

/**
 * A player as their open strikes have them. Published with the first of them, and changed by their turns.
 *
 * @param sprintSpent whether a strike that the live player doesn't know of yet has ended the sprint
 */
record Attacker(Weapon weapon, boolean sprintSpent) {
    private static final Kind<Attacker> KIND = Kind.inMemory(220, "attacker");

    static SlotKey<Attacker> key(int dimension, UUID player) {
        return new SlotKey<>(dimension, KIND, player.getMostSignificantBits(), player.getLeastSignificantBits());
    }

    Attacker withSprintSpent() {
        return new Attacker(this.weapon, true);
    }
}
