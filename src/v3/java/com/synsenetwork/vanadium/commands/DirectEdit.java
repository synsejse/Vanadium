package com.synsenetwork.vanadium.commands;

/** A large command that changes blocks in visits. {@link DirectEdits} decides when it has one. Server thread. */
public interface DirectEdit {
    /** The first word of the command, for the log. */
    String command();

    /** What is left of it: once it has made its copy, it reads nothing any more. Never grows. */
    EditArea area();

    /**
     * Goes on for a while, with one position at least.
     *
     * @return false if it could do nothing, as it waits for terrain
     */
    boolean visit(long budgetNanos);

    boolean isEnded();

    /** Leaves the world as it is by now and tells the sender. Does nothing after the end. */
    void cancel(String reason);
}
