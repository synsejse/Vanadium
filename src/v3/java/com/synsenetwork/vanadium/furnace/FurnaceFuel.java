package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.ItemIdentity;
import org.jspecify.annotations.Nullable;

/**
 * What an item does in the fuel slot, which can also be one that doesn't burn. Any thread.
 *
 * @param burnTime in ticks; 0 if it doesn't burn
 * @param speed    what it divides cooking times by
 * @param leftover the single item that stays in the slot once the last of these is used up, or null for none
 * @param filled   the single item that a wet sponge makes of it, or null if that does nothing to it
 */
record FurnaceFuel(ItemIdentity item, int burnTime, float speed, @Nullable FurnaceFuel leftover,
                   @Nullable FurnaceFuel filled) {
}
