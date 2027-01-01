package com.synsenetwork.vanadium.poi;

import java.util.UUID;

/**
 * Called by every probe that has its answer, before anybody else gets it. Only tests have one that does something: it
 * holds the villager's probe, and with it that turn's worker.
 */
@FunctionalInterface
public interface ProbeGate {
    ProbeGate OPEN = _ -> {
    };

    /** On the turn's worker. */
    void answered(UUID villager);
}
