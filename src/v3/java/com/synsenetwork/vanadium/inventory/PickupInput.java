package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.SlotKey;

/**
 * A player touched a drop. Everything it names has the life that it had at the touch, and is not touched in a later
 * one. Sending it again settles nothing twice.
 *
 * @param playerLife    of the player's body; it also counts the inputs
 * @param routeLife     of what ties the player to a connection and a dimension
 * @param inventoryLife of the inventory that the player had
 * @param sequence      1 for the first input of {@code playerLife}, and one more for each after it. At most
 *                      {@link PickupReceipts#RETAINED} can be without an answer.
 * @param dropLife      of the {@link DroppedStack}, not of its body
 */
public record PickupInput(long playerLife, long routeLife, SlotKey<PlayerInventory> inventory, long inventoryLife,
                          long sequence, SlotKey<DroppedStack> drop, long dropLife) {
    public PickupInput {
        if (sequence < 1) {
            throw new IllegalArgumentException("the first input is 1, not " + sequence);
        }
    }
}
