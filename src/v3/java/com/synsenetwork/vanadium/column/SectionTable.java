package com.synsenetwork.vanadium.column;

import it.unimi.dsi.fastutil.HashCommon;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Values by packed section position, about as many as the table was made for. Any thread. A bucket is an immutable
 * chain that a change replaces as a whole, so a lookup never waits, boxes or allocates, and the array never grows.
 */
final class SectionTable<V> {
    /** @param section packed section position */
    private record Node<V>(long section, V value, @Nullable Node<V> next) {
    }

    private final AtomicReferenceArray<@Nullable Node<V>> buckets;

    /** @param expected how many values there are at most, for a bucket each */
    SectionTable(int expected) {
        this.buckets = new AtomicReferenceArray<>(HashCommon.nextPowerOfTwo(expected));
    }

    /** @param section packed section position */
    @Nullable V get(long section) {
        return find(this.buckets.get(this.indexOf(section)), section);
    }

    /** Returns the value that is there already and stays, or null if there was none. */
    @Nullable V putIfAbsent(long section, V value) {
        int index = this.indexOf(section);
        while (true) {
            Node<V> head = this.buckets.get(index);
            V present = find(head, section);
            if (present != null) {
                return present;
            }

            // Only fails if another thread has finished a change of this bucket.
            if (this.buckets.compareAndSet(index, head, new Node<>(section, value, head))) {
                return null;
            }
        }
    }

    /** Removes this very value; another one at the section stays. */
    void remove(long section, V value) {
        int index = this.indexOf(section);
        while (true) {
            Node<V> head = this.buckets.get(index);
            Node<V> rest = without(head, section, value);
            if (rest == head || this.buckets.compareAndSet(index, head, rest)) {
                return;
            }
        }
    }

    /** Values that are added meanwhile can stay. */
    void clear() {
        for (int i = 0; i < this.buckets.length(); i++) {
            this.buckets.set(i, null);
        }
    }

    private static <V> @Nullable V find(@Nullable Node<V> head, long section) {
        for (Node<V> node = head; node != null; node = node.next) {
            if (node.section == section) {
                return node.value;
            }
        }
        return null;
    }

    /** The same chain if the value isn't in it at the section. */
    private static <V> @Nullable Node<V> without(@Nullable Node<V> head, long section, V value) {
        Node<V> removed = head;
        while (removed != null && (removed.section != section || removed.value != value)) {
            removed = removed.next;
        }
        if (removed == null) {
            return head;
        }

        Node<V> rest = removed.next;
        for (Node<V> node = head; node != removed; node = node.next) {
            rest = new Node<>(node.section, node.value, rest);
        }
        return rest;
    }

    private int indexOf(long section) {
        return (int) HashCommon.mix(section) & this.buckets.length() - 1;
    }
}
