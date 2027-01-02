package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.publication.Kind;
import org.jspecify.annotations.Nullable;

/**
 * What a player has in a merchant's menu: the payment, the inventory and the cursor. Nobody changes it.
 *
 * @param slots    by the menu's own numbers, with the cursor after them. {@link #RESULT} is always empty here: what is
 *                 in the live slot follows from the payment and the {@link MerchantStock}
 * @param selected the index of the selected offer. Vanilla takes 0 for any offer
 */
record TradeTable(HeldSlots slots, int selected) {
    static final Kind<TradeTable> KIND = Kind.inMemory(270, "trade table");

    static final int FIRST_PAYMENT = 0;
    static final int SECOND_PAYMENT = 1;
    static final int RESULT = 2;

    /** The main inventory and the hotbar behind it. */
    static final int INVENTORY_START = 3;
    static final int CURSOR = 39;
    static final int SIZE = CURSOR + 1;

    @Nullable HeldStack get(int slot) {
        return this.slots.get(slot);
    }
}
