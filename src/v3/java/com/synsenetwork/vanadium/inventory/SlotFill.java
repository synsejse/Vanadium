package com.synsenetwork.vanadium.inventory;

import org.jspecify.annotations.Nullable;

/**
 * Puts one stack into slots, as far as it fits. The caller offers it the slots in the order that vanilla would try
 * them. Private to a turn, and nothing it was given changes.
 */
final class SlotFill {
    private final HeldSlots before;
    private final HeldStack stack;

    /** The slots with what was added, or null as long as nothing was. */
    private @Nullable HeldStack @Nullable [] changed;

    /** How many have no slot yet. */
    private int left;

    SlotFill(HeldSlots before, HeldStack stack) {
        this.before = before;
        this.stack = stack;
        this.left = stack.count();
    }

    /** Adds to the slot if the same item is in it. */
    void merge(int slot) {
        HeldStack there = this.get(slot);
        if (there != null && there.item() == this.stack.item()) {
            this.add(slot, there.count());
        }
    }

    /** Uses the slot if it is empty. */
    void place(int slot) {
        if (this.get(slot) == null) {
            this.add(slot, 0);
        }
    }

    private void add(int slot, int there) {
        int added = Math.min(this.left, this.stack.item().maxCount() - there);
        if (added <= 0) {
            return;
        }

        if (this.changed == null) {
            this.changed = this.before.copyStacks();
        }
        this.changed[slot] = this.stack.withCount(there + added);
        this.left -= added;
    }

    private @Nullable HeldStack get(int slot) {
        return this.changed == null ? this.before.get(slot) : this.changed[slot];
    }

    int moved() {
        return this.stack.count() - this.left;
    }

    /** What has found no slot, or null if everything has. */
    @Nullable HeldStack rest() {
        return this.left == 0 ? null : this.stack.withCount(this.left);
    }

    /** The slots as they are then. Ends the fill. */
    HeldSlots slots() {
        return this.changed == null ? this.before : new HeldSlots(this.changed);
    }
}
