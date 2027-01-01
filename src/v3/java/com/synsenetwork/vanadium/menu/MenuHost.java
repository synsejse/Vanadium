package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import org.jspecify.annotations.Nullable;

/**
 * The live menu of one click. An interface so that tests of {@link PublishedMenus} need no world. Slots have the menu's
 * numbers, and the cursor comes after them. Server thread.
 */
interface MenuHost {
    /** @param stack null for an empty slot */
    boolean isExactly(int slot, @Nullable HeldStack stack);

    /** Whether the slot has a stack of exactly this item that isn't full. An empty slot doesn't. */
    boolean hasRoomFor(int slot, ItemIdentity item);

    /** A copy of what is there. Null if the slot is empty. */
    @Nullable HeldStack hold(int slot);

    /**
     * Has vanilla handle the click. Called at most once.
     *
     * @param result what is used in place of vanilla's own work, if the slots still are as it has them. Null if
     *               vanilla has to do all of it
     * @return whether the live slots have exactly this result
     */
    boolean land(@Nullable ClickResult result);
}
