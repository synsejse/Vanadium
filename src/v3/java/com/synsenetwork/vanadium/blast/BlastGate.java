package com.synsenetwork.vanadium.blast;

/** Called by every turn that has traced a blast, before the host can see the result. Only tests have one that waits. */
@FunctionalInterface
public interface BlastGate {
    BlastGate OPEN = _ -> {
    };

    /** On the turn's worker. */
    void traced(BlastOrigin origin);
}
