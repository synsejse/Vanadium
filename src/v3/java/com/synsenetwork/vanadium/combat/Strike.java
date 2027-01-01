package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import org.jspecify.annotations.Nullable;

/**
 * One attack between the click and its end on the server thread. The turn publishes the blow together with what it
 * does to the attacker and the target, so a strike has at most one.
 *
 * @param blow null until a turn has decided it
 */
record Strike(Swing swing, @Nullable Blow blow) {
    private static final Kind<Strike> KIND = Kind.inMemory(222, "strike");

    /** @param number one that no other strike of the level has */
    static SlotKey<Strike> key(int dimension, long number) {
        return new SlotKey<>(dimension, KIND, number);
    }

    Strike decided(Blow blow) {
        return new Strike(this.swing, blow);
    }
}
