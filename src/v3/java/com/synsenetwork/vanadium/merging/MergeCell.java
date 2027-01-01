package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Slot;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Some of the items in one cell of {@link MergeCells}, at least one: their slots. What they are is only there. Each
 * change makes another object. Immutable. Any thread.
 */
final class MergeCell {
    static final Kind<MergeCell> KIND = Kind.inMemory(231, "merging cells");

    private final Slot<MergeItem>[] items;

    private MergeCell(Slot<MergeItem>[] items) {
        this.items = items;
    }

    /** An array can't be made of a generic type. */
    @SuppressWarnings("unchecked")
    static MergeCell of(Slot<MergeItem> item) {
        return new MergeCell((Slot<MergeItem>[]) new Slot<?>[] {item});
    }

    int size() {
        return this.items.length;
    }

    Slot<MergeItem> item(int index) {
        return this.items[index];
    }

    MergeCell with(Slot<MergeItem> item) {
        int size = this.items.length;
        Slot<MergeItem>[] items = Arrays.copyOf(this.items, size + 1);
        items[size] = item;
        return new MergeCell(items);
    }

    /** Null if nothing is left. */
    @Nullable MergeCell without(Slot<MergeItem> item) {
        int last = this.items.length - 1;
        for (int i = 0; i <= last; i++) {
            if (this.items[i] != item) {
                continue;
            }
            if (last == 0) {
                return null;
            }

            Slot<MergeItem>[] items = Arrays.copyOf(this.items, last);
            if (i < last) {
                items[i] = this.items[last];
            }
            return new MergeCell(items);
        }
        throw new IllegalArgumentException(item + " is not in its cell");
    }
}
