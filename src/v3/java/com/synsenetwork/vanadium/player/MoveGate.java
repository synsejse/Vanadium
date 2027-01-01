package com.synsenetwork.vanadium.player;

import java.util.UUID;

/**
 * Called by every turn that has worked a move out and not handed the answer over yet. Only tests have one that does
 * something: it holds the turn of the player that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface MoveGate {
    MoveGate OPEN = _ -> {
    };

    /** On the turn's worker. Once per attempt. */
    void solved(UUID player);
}
