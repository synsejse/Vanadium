package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Slot;

import java.util.UUID;

/** A mob or player with open strikes. The host's, except what is final and {@link #life}. */
final class OpenTarget {
    final UUID id;
    final Slot<Target> slot;

    /** The published one's. Written before the first strike is handed to a turn. */
    long life;

    /** How many of the published changes the live target has had. */
    long revision;

    /** Strikes that haven't ended. */
    int open;

    /** The live target went another way than the published one, so what is decided on top of that is wrong. */
    boolean broken;

    OpenTarget(UUID id, Slot<Target> slot) {
        this.id = id;
        this.slot = slot;
    }
}
