package com.synsenetwork.vanadium.publication;

/**
 * Called at each step of a publication and of a save cut. Only tests have one that does something: it holds or fails
 * the thread.
 */
@FunctionalInterface
interface StepGate {
    /** What the thread has just done. */
    enum Step {
        /** Once per change. */
        CLAIMED,
        /** All claims are installed, and the generation known from before them is about to be announced. */
        ALL_CLAIMED,
        VALIDATED,
        DECIDED,
        RECORDED,
        /** A cut, as {@link StepGate#CUT}, has ended the generation, but publishers can not find it yet. */
        GENERATION_ENDED
    }

    /** In place of the publisher's number: the thread that begins a save cut. */
    int CUT = -1;

    StepGate OPEN = (_, _) -> {
    };

    void pass(int publisher, Step step);
}
