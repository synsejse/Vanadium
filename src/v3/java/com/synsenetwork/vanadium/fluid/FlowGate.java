package com.synsenetwork.vanadium.fluid;

/** Called by every turn that has solved flows, before the host can see the result. Only tests have one that waits. */
@FunctionalInterface
public interface FlowGate {
    FlowGate OPEN = _ -> {
    };

    /**
     * On the turn's worker.
     *
     * @param section packed position of the section that the flows are in
     */
    void solved(long section);
}
