package com.synsenetwork.vanadium.publication;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * The one place that says what is at a key. It stays the same while objects come and go there. Any thread reads it
 * without waiting, and only a {@link Publisher} changes it. {@link Slots} hands it out.
 */
public final class Slot<T> {
    private static final VarHandle HEAD;

    static {
        try {
            HEAD = MethodHandles.lookup().findVarHandle(Slot.class, "head", Head.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** What a slot can hold. */
    sealed interface Head<T> permits Image, Claim, Forgotten {
    }

    /** The end of a slot that {@link Slots} no longer knows: no image is its head again, so every plan on it fails. */
    record Forgotten<T>(Image<T> last) implements Head<T> {
    }

    private final Slots owner;
    private final SlotKey<T> key;
    private volatile Head<T> head;

    Slot(Slots owner, SlotKey<T> key) {
        this.owner = owner;
        this.key = key;
        this.head = new Image<>(this, 0, 0, null);
    }

    public SlotKey<T> key() {
        return this.key;
    }

    /**
     * The published image, also while a change is under way; never waits. It can be old by the time it is used:
     * {@link Plan#require(Image)} makes a change depend on it, and two observed images need not belong together.
     */
    public Image<T> observe() {
        Head<T> head = this.head;
        if (head instanceof Image<T> image) {
            return image;
        }
        if (head instanceof Claim<T> claim) {
            return claim.visible();
        }
        return ((Forgotten<T>) head).last();
    }

    /** The slots of the server that this one belongs to. */
    Slots owner() {
        return this.owner;
    }

    Head<T> head() {
        return this.head;
    }

    boolean replaceHead(Image<T> expected, Head<T> head) {
        return HEAD.compareAndSet(this, expected, head);
    }

    /** For the publisher whose claim is in the slot. */
    void setHead(Image<T> image) {
        this.head = image;
    }

    boolean isForgotten() {
        return this.head instanceof Forgotten;
    }

    @Override
    public String toString() {
        return this.key.toString();
    }
}
