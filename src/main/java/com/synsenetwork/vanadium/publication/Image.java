package com.synsenetwork.vanadium.publication;

import org.jspecify.annotations.Nullable;

/**
 * One committed version of a slot: a value, or that there is none. Plans tell images apart by identity, and a replaced
 * image never becomes current again, so holding the current one proves that nothing has changed since it was read.
 */
public final class Image<T> implements Slot.Head<T> {
    private final Slot<T> slot;
    private final long life;
    private final long revision;
    private final @Nullable T value;

    Image(Slot<T> slot, long life, long revision, @Nullable T value) {
        this.slot = slot;
        this.life = life;
        this.revision = revision;
        this.value = value;
    }

    public Slot<T> slot() {
        return this.slot;
    }

    /**
     * Which of the objects that were at this key, one after the other. Later ones have higher numbers, and no two
     * objects of one server share one. An absent image has the life that ended, or 0 if there was none.
     */
    public long life() {
        return this.life;
    }

    /** Counts the changes within the life. */
    public long revision() {
        return this.revision;
    }

    public boolean isPresent() {
        return this.value != null;
    }

    /** Null if nothing is at the key. */
    public @Nullable T value() {
        return this.value;
    }

    /** Whether the slot holds this very image, with no claim on it, not even one that will be given up. */
    boolean isHead() {
        return this.slot.head() == this;
    }

    /** Whether this replaced the other one, which is of the same key. */
    boolean isNewerThan(Image<?> other) {
        return this.life == other.life ? this.revision > other.revision : this.life > other.life;
    }

    @Override
    public String toString() {
        return this.slot.key() + "@" + this.life + "." + this.revision + "=" + this.value;
    }
}
