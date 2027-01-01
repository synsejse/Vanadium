package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.inventory.DroppedStack;
import com.synsenetwork.vanadium.publication.SlotKey;

import java.util.UUID;

/** The host's record of a drop that is published, which it is for as long as somebody's pickup of it is open. */
final class PublishedDrop {
    final UUID id;
    final SlotKey<DroppedStack> key;
    final long life;

    /** How many requests name it that the host hasn't finished. */
    int open;

    /** The revision of the published stack that the live one corresponds to. */
    long revision;

    /** A transfer was discarded, so what was published after it never happened to the live drop. */
    boolean broken;

    PublishedDrop(UUID id, SlotKey<DroppedStack> key, long life) {
        this.id = id;
        this.key = key;
        this.life = life;
    }
}
