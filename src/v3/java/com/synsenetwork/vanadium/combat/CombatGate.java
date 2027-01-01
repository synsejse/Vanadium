package com.synsenetwork.vanadium.combat;

import java.util.UUID;

/**
 * Called by every turn that has worked out a blow and not claimed anything yet. Only tests have one that does
 * something: it holds the turn of the attacker that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface CombatGate {
    CombatGate OPEN = (_, _) -> {
    };

    /** On the turn's worker. Once per attempt. */
    void decided(UUID attacker, UUID target);
}
