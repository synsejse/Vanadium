package com.synsenetwork.vanadium.spawning;

/**
 * Called by every count that begins. Only tests have one that does something: it holds the count, and with it that
 * turn's worker.
 */
@FunctionalInterface
public interface CountGate {
    CountGate OPEN = () -> {
    };

    /** On the turn's worker. */
    void counting();
}
