package com.synsenetwork.vanadium.publication;

import org.jspecify.annotations.Nullable;

/** The slots of one server by key: at most one at a time for each. Any thread. */
public final class Slots {
    /** For a few hundred thousand slots at two or three per bucket; 1 MiB of references. */
    private static final int BUCKETS = 1 << 17;

    private final SlotTable slots;

    Slots() {
        this(BUCKETS);
    }

    /** For tests, which make keys share a bucket. */
    Slots(int buckets) {
        this.slots = new SlotTable(buckets);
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
                found = this.slots.putIfAbsent(created);
                if (found == null) {
                    return created;
                }
            }
            if (!found.isForgotten()) {
                return typed(found);
            }

            this.slots.remove(found);
        }
    }

    /**
     * {@link #slot(SlotKey)} by the parts of the key, for those who look at the same slots again and again. Makes a key
     * only together with a slot.
     */
    public <T> Slot<T> slot(int dimension, Kind<T> kind, long high, long low) {
        Slot<T> found = this.find(dimension, kind, high, low);
        return found != null ? found : this.slot(new SlotKey<>(dimension, kind, high, low));
    }

    /**
     * The slot at the key with these parts, or null if there is none, which means that nothing is at the key. Creates
     * and allocates nothing, for those who look at many keys that are mostly empty.
     */
    public <T> @Nullable Slot<T> find(int dimension, Kind<T> kind, long high, long low) {
        Slot<?> found = this.slots.get(dimension, kind, high, low);
        return found == null || found.isForgotten() ? null : typed(found);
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

        this.slots.remove(slot);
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
