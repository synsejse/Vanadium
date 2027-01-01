package com.synsenetwork.vanadium.randomtick;

/** Called by every turn that has drawn ticks, before the host can see them. Only tests have one that waits. */
@FunctionalInterface
public interface DrawGate {
    DrawGate OPEN = (_, _) -> {
    };

    /** On the turn's worker. */
    void drawn(int chunkX, int chunkZ);
}
