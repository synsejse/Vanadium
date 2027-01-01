package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.SlotKey;

/**
 * The slots of a container that a hopper reaches from its side, in vanilla's order. The host prepares it when the
 * blocks change, because asking a {@code WorldlyContainer} is vanilla's code. It leaves out slots that take or give
 * only some items, such as a furnace's fuel: a transfer asks nobody about the item.
 */
public final class ContainerFace {
    private final SlotKey<ContainerInventory> key;
    private final long life;
    private final int[] slots;

    /** @param life the container that the slots belong to. Another one at the same place is not touched. */
    public ContainerFace(SlotKey<ContainerInventory> key, long life, int... slots) {
        if (slots.length > HeldSlots.MAX_SIZE) {
            throw new IllegalArgumentException(slots.length + " slots, more than " + HeldSlots.MAX_SIZE);
        }
        this.key = key;
        this.life = life;
        this.slots = slots.clone();
    }

    /** All slots of a container that is the same from each side, such as a hopper or a single chest. */
    public static ContainerFace whole(SlotKey<ContainerInventory> key, long life, int size) {
        int[] slots = new int[size];
        for (int i = 0; i < size; i++) {
            slots[i] = i;
        }
        return new ContainerFace(key, life, slots);
    }

    SlotKey<ContainerInventory> key() {
        return this.key;
    }

    long life() {
        return this.life;
    }

    int size() {
        return this.slots.length;
    }

    /** The container's number of the face's slot. */
    int slot(int index) {
        return this.slots[index];
    }
}
