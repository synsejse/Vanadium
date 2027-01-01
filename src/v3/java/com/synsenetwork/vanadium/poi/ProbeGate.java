package com.synsenetwork.vanadium.poi;

import java.util.UUID;

/**
 * Called by every probe that has found a way, before anybody else gets it. One that ends without a way doesn't come
 * here. Only tests have a gate that does something: it holds the villager's probe, and with it that turn's worker.
 */
@FunctionalInterface
public interface ProbeGate {
    ProbeGate OPEN = _ -> {
    };

    /** On the turn's worker. */
    void found(UUID villager);
}
