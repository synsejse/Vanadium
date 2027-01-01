package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.inventory.DroppedStack;
import com.synsenetwork.vanadium.inventory.PickupReceipt;
import com.synsenetwork.vanadium.inventory.PlayerInventory;

/**
 * What a published pickup moved, and from which state. The live player and drop get it only if they are still as it
 * says.
 *
 * @param receipt      with something moved
 * @param drop         what was on the ground before
 * @param dropRevision of the image with {@code drop}
 */
record PickupTransfer(PickupReceipt receipt, PickerBody body, PlayerInventory before, PlayerInventory after,
                      DroppedStack drop, long dropRevision) {
}
