package com.synsenetwork.vanadium.streaming;

/**
 * Called by every turn that encodes a chunk, before it does. Only tests have one that does something: it holds the
 * chunk, and with it that turn's worker.
 */
@FunctionalInterface
public interface StreamingGate {
    StreamingGate OPEN = _ -> {
    };

    /**
     * On the turn's worker.
     *
     * @param chunk its packed position
     */
    void encoding(long chunk);
}
