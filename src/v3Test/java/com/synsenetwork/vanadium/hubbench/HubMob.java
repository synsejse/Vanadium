package com.synsenetwork.vanadium.hubbench;

import java.util.concurrent.atomic.AtomicInteger;

/** One animal of the hub, as {@link MobStalls} counts its turns. */
final class HubMob {
    /** Its network ID. */
    final int entity;

    /** Turns that published its next state. Any thread. */
    final AtomicInteger turns = new AtomicInteger();

    /** Of them, those before the measured time; below 0 if it wasn't there yet. The server thread's. */
    int turnsBefore = -1;

    HubMob(int entity) {
        this.entity = entity;
    }
}
