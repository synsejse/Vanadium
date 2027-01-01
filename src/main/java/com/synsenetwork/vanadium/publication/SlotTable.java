package com.synsenetwork.vanadium.publication;

import it.unimi.dsi.fastutil.HashCommon;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The slots of {@link Slots} by key. Any thread. A bucket is an immutable chain that a change replaces as a whole, so a
 * lookup reads one array element, never waits and allocates nothing. The array never grows: nobody has to move or wait
 * for entries, and what is removed leaves nothing behind. Beyond a slot per bucket, lookups get slower by degrees.
 */
final class SlotTable {
    private record Node(Slot<?> slot, @Nullable Node next) {
    }

    private final AtomicReferenceArray<@Nullable Node> buckets;

    /** @param buckets rounded up to a power of two */
    SlotTable(int buckets) {
        this.buckets = new AtomicReferenceArray<>(HashCommon.nextPowerOfTwo(buckets));
    }

    @Nullable Slot<?> get(SlotKey<?> key) {
        return this.get(key.dimension(), key.kind(), key.high(), key.low());
    }

    /** The same by the parts of the key, for a lookup that makes no key. */
    @Nullable Slot<?> get(int dimension, Kind<?> kind, long high, long low) {
        return find(this.buckets.get(this.indexOf(dimension, kind, high, low)), dimension, kind, high, low);
    }

    /** Adds the slot at its key. Returns the one that is there already and stays, or null if there was none. */
    @Nullable Slot<?> putIfAbsent(Slot<?> slot) {
        SlotKey<?> key = slot.key();
        int index = this.indexOf(key);
        while (true) {
            Node head = this.buckets.get(index);
            Slot<?> present = find(head, key.dimension(), key.kind(), key.high(), key.low());
            if (present != null) {
                return present;
            }

            // Only fails if another thread has finished a change of this bucket.
            if (this.buckets.compareAndSet(index, head, new Node(slot, head))) {
                return null;
            }
        }
    }

    /** Removes this very slot; another one at its key stays. */
    void remove(Slot<?> slot) {
        int index = this.indexOf(slot.key());
        while (true) {
            Node head = this.buckets.get(index);
            Node rest = without(head, slot);
            if (rest == head || this.buckets.compareAndSet(index, head, rest)) {
                return;
            }
        }
    }

    private static @Nullable Slot<?> find(@Nullable Node head, int dimension, Kind<?> kind, long high, long low) {
        for (Node node = head; node != null; node = node.next) {
            SlotKey<?> key = node.slot.key();
            if (key.low() == low && key.high() == high && key.kind() == kind && key.dimension() == dimension) {
                return node.slot;
            }
        }
        return null;
    }

    /** The same chain if the slot isn't in it. */
    private static @Nullable Node without(@Nullable Node head, Slot<?> slot) {
        Node removed = head;
        while (removed != null && removed.slot != slot) {
            removed = removed.next;
        }
        if (removed == null) {
            return head;
        }

        Node rest = removed.next;
        for (Node node = head; node != removed; node = node.next) {
            rest = new Node(node.slot, rest);
        }
        return rest;
    }

    private int indexOf(SlotKey<?> key) {
        return this.indexOf(key.dimension(), key.kind(), key.high(), key.low());
    }

    /**
     * Mixes each part of the key: the record's own hash puts all chunks with the same {@code x ^ z} in one place, whose
     * packed positions have a coordinate in each half.
     */
    private int indexOf(int dimension, Kind<?> kind, long high, long low) {
        long owner = (long) dimension << Integer.SIZE | Integer.toUnsignedLong(kind.order());
        long hash = HashCommon.mix(HashCommon.mix(HashCommon.mix(owner) ^ high) ^ low);
        return (int) hash & this.buckets.length() - 1;
    }
}
