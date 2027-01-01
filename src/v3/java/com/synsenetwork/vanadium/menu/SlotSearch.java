package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.ItemIdentity;

import java.util.List;

/**
 * Where a click with shift looked for room, and so what it depends on besides the slots that it changes: none of the
 * others that it passed has room now. Both ranges begin at {@code first} and leave out their end.
 *
 * @param item     what had to go somewhere
 * @param first    the menu's number, like the two ends
 * @param step     1, or -1 for backwards
 * @param mergeEnd up to here it looked for stacks to fill up
 * @param spaceEnd up to here it found no empty slot
 */
record SlotSearch(ItemIdentity item, int first, int step, int mergeEnd, int spaceEnd) {
    /**
     * Host. Whether the same search would still end in the same slots.
     *
     * @param changes the click's, whose slots are as it had them: the filled stacks in the order of the search, then
     *                the empty slot if it took one, and last the clicked slot, which is never searched
     */
    boolean isCurrent(List<SlotChange> changes, MenuHost host) {
        int next = 0;
        for (int slot = this.first; slot != this.mergeEnd; slot += this.step) {
            if (changes.get(next).slot() == slot) {
                next++;
            } else if (host.hasRoomFor(slot, this.item)) {
                return false;
            }
        }

        for (int slot = this.first; slot != this.spaceEnd; slot += this.step) {
            if (host.isExactly(slot, null)) {
                return false;
            }
        }
        return true;
    }
}
