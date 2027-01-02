package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import org.jspecify.annotations.Nullable;

/**
 * What a click makes of one slot. The live slot has to hold {@code before} exactly when that is done to it. If both
 * are the same object, the click only depends on the slot.
 *
 * @param slot   the menu's number, where the cursor comes after all slots
 * @param before null if the slot was empty
 * @param after  null if it is then
 */
public record SlotChange(int slot, @Nullable HeldStack before, @Nullable HeldStack after) {
    boolean isChange() {
        return this.before != this.after;
    }
}
