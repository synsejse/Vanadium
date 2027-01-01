package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.SlotKey;

import java.util.Objects;

/**
 * The slots of a container that a hopper reaches from its side, in vanilla's order. The host prepares it when the
 * blocks change, because asking a {@code WorldlyContainer} is vanilla's code. It leaves out slots that take or give
 * only some items, such as a furnace's fuel: a transfer asks nobody about the item.
 */
public final class ContainerFace {
    /** Each slot at its own number, for the faces that have all slots: a hopper's turn makes some for every item. */
    private static final int[] ALL_SLOTS = new int[HeldSlots.MAX_SIZE];

    static {
        for (int i = 0; i < ALL_SLOTS.length; i++) {
            ALL_SLOTS[i] = i;
        }
    }

    private final SlotKey<ContainerInventory> key;
    private final long life;

    /** The first {@link #size} count. Never changed. */
    private final int[] slots;
    private final int size;

    /** @param life the container that the slots belong to. Another one at the same place is not touched. */
    public ContainerFace(SlotKey<ContainerInventory> key, long life, int... slots) {
        this(key, life, slots.clone(), slots.length);
    }

    private ContainerFace(SlotKey<ContainerInventory> key, long life, int[] slots, int size) {
        if (size < 0 || size > HeldSlots.MAX_SIZE) {
            throw new IllegalArgumentException("expected 0 to " + HeldSlots.MAX_SIZE + " slots, got " + size);
        }
        this.key = key;
        this.life = life;
        this.slots = slots;
        this.size = size;
    }

    /** All slots of a container that is the same from each side, such as a hopper or a single chest. */
    public static ContainerFace whole(SlotKey<ContainerInventory> key, long life, int size) {
        return new ContainerFace(key, life, ALL_SLOTS, size);
    }

    /** All slots of the container in a present image. */
    static ContainerFace whole(Image<ContainerInventory> image) {
        ContainerInventory inventory = Objects.requireNonNull(image.value());
        return whole(image.slot().key(), image.life(), inventory.slots().size());
    }

    SlotKey<ContainerInventory> key() {
        return this.key;
    }

    long life() {
        return this.life;
    }

    int size() {
        return this.size;
    }

    /** The container's number of the face's slot. */
    int slot(int index) {
        return this.slots[index];
    }
}
