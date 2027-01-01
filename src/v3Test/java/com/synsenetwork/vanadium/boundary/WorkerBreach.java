package com.synsenetwork.vanadium.boundary;

/**
 * A worker was about to touch the live world. Its stack trace is that of the access. An error, because Minecraft
 * catches exceptions in some of the places that it passes on its way.
 */
public final class WorkerBreach extends AssertionError {
    private final String access;
    private final String owner;

    /**
     * @param access the guarded method
     * @param detail what it was called for, or empty
     * @param owner  whose turn it was, in words
     */
    WorkerBreach(String access, String detail, String owner) {
        super(Thread.currentThread().getName() + " called " + access + detail + " in a turn of " + owner);
        this.access = access;
        this.owner = owner;
    }

    public String access() {
        return this.access;
    }

    public String owner() {
        return this.owner;
    }
}
