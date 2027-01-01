package com.synsenetwork.vanadium.publication;

import org.jspecify.annotations.Nullable;

/**
 * Stands in a slot while a plan that changes it is published. All claims of a plan share one decision, which is why
 * all its changes are seen at once: readers take the old images before it and the new ones after it. The decision is
 * the plan's first claim, so that a plan with one change needs no other object.
 */
final class Claim<T> implements Slot.Head<T> {
    private final Image<T> before;
    private final Image<T> after;

    /** The claim whose {@link #committed} counts for this one. */
    private final Claim<?> decision;

    /** Only set on the decision, and only by the publisher, once. */
    private volatile boolean committed;

    /** @param decision the plan's first claim, or null if this is the first */
    Claim(Image<T> before, Image<T> after, @Nullable Claim<?> decision) {
        this.before = before;
        this.after = after;
        this.decision = decision == null ? this : decision;
    }

    Claim<?> decision() {
        return this.decision;
    }

    Image<T> after() {
        return this.after;
    }

    /** Takes the slot if it still holds the image that the plan began with. */
    boolean tryInstall() {
        return this.before.slot().replaceHead(this.before, this);
    }

    /** Publishes all changes of the plan; for the decision only. */
    void commit() {
        this.committed = true;
    }

    /** What readers of the slot see. */
    Image<T> visible() {
        return this.decision.committed ? this.after : this.before;
    }

    /** Ends the claim if it was installed. Nobody else changes a claimed slot, so looking first is enough. */
    void release() {
        Slot<T> slot = this.before.slot();
        if (slot.head() == this) {
            slot.setHead(this.visible());
        }
    }

    Slot<T> slot() {
        return this.before.slot();
    }
}
