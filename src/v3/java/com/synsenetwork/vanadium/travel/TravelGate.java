package com.synsenetwork.vanadium.travel;

import java.util.UUID;

/**
 * Called by every turn that has looked for a portal's place, before the host can see the result. Only tests have one
 * that does something: it holds the traveller's turn, and with it that turn's worker.
 */
@FunctionalInterface
public interface TravelGate {
    TravelGate OPEN = _ -> {
    };

    /** On the turn's worker. */
    void searched(UUID traveller);
}
