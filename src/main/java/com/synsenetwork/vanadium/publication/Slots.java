package com.synsenetwork.vanadium.publication;

import org.jctools.maps.NonBlockingHashMap;

/** The slots of one server by key: at most one at a time for each. Any thread. */
public final class Slots {
    private final NonBlockingHashMap<SlotKey<?>, Slot<?>> slots = new NonBlockingHashMap<>();

    Slots() {
    }

    /**
     * The slot at the key, with an absent image if nothing was there yet. Whoever keeps it asks again after
     * {@link PublishResult#RETRY}, because it may have been forgotten.
     */
    public <T> Slot<T> slot(SlotKey<T> key) {
        while (true) {
            Slot<?> found = this.slots.get(key);
            if (found == null) {
                Slot<T> created = new Slot<>(this, key);
                found = this.slots.putIfAbsent(key, created);
                if (found == null) {
                    return created;
                }
            }
            if (!found.isForgotten()) {
                return typed(found);
            }

            this.slots.remove(key, found);
        }
    }

    /**
     * Drops a slot with nothing in it, so that keys that never come back cost no memory. Old plans on it fail, also
     * those that only require its absence. False if something is there or a change is under way.
     */
    public <T> boolean forget(Slot<T> slot) {
        this.checkOwns(slot);
        if (!(slot.head() instanceof Image<T> image) || image.isPresent()
                || !slot.replaceHead(image, new Slot.Forgotten<>(image))) {
            return false;
        }

        this.slots.remove(slot.key(), slot);
        return true;
    }

    /** Refuses what an earlier server in this JVM left behind. */
    void checkOwns(Slot<?> slot) {
        if (slot.owner() != this) {
            throw new IllegalArgumentException(slot + " belongs to another server");
        }
    }

    /** A slot is only ever stored at its own key. */
    @SuppressWarnings("unchecked")
    private static <T> Slot<T> typed(Slot<?> slot) {
        return (Slot<T>) slot;
    }
}
