package com.synsenetwork.vanadium.runtime;

import com.synsenetwork.vanadium.turn.TurnHandle;

/**
 * A turn that threw, and whose owner gets no other.
 *
 * @param owner  who it was, in words
 * @param worker the name of the thread it ran on
 * @param slot   the newest that was due when it failed
 */
public record TurnFailure(String owner, String worker, long slot, Throwable thrown) {
    /** On the worker that ran the turn. */
    public static TurnFailure of(TurnHandle handle, long slot, Throwable thrown) {
        return new TurnFailure(describeOwner(handle), Thread.currentThread().getName(), slot, thrown);
    }

    public String describe() {
        return "a turn of " + this.owner + " failed on " + this.worker + " at slot " + this.slot;
    }

    /** What the owner says of itself, its priority and its home. A report must not fail on its subject. */
    public static String describeOwner(TurnHandle handle) {
        String name;
        try {
            name = String.valueOf(handle.turn());
        } catch (RuntimeException e) {
            name = handle.turn().getClass().getName() + ", which can't describe itself: " + e;
        }
        return name + " (" + handle.priority() + ", home worker " + (handle.home() + 1) + ")";
    }
}
