package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.world.entity.player.Inventory;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * What a player carries and wears. Whoever publishes a player's new life, on joining or respawning, creates the
 * inventory again in the same plan, so that an input can name the inventory it was meant for.
 *
 * @param slots    numbered as in vanilla's {@link Inventory}, armour and offhand included
 * @param selected the hotbar slot in the main hand
 */
public record PlayerInventory(HeldSlots slots, int selected) {
    public static final Kind<PlayerInventory> KIND = Kind.saved(201, "player inventory");

    public PlayerInventory {
        if (!Inventory.isHotbarSlot(selected)) {
            throw new IllegalArgumentException("slot " + selected + " is not in the hotbar");
        }
        if (slots.size() <= Inventory.SLOT_OFFHAND) {
            throw new IllegalArgumentException("a player has more than " + slots.size() + " slots");
        }
    }

    /** @param dimension the number for what belongs to no dimension, because the player takes it along */
    public static SlotKey<PlayerInventory> key(int dimension, UUID player) {
        return new SlotKey<>(dimension, KIND, player.getMostSignificantBits(), player.getLeastSignificantBits());
    }

    /** The thread that owns vanilla's inventory. */
    public static PlayerInventory of(Inventory inventory, ItemIdentities identities) {
        return new PlayerInventory(HeldSlots.of(inventory, identities), inventory.getSelectedSlot());
    }

    /** Replaces everything in vanilla's inventory. The thread that owns it. */
    public void writeTo(Inventory inventory) {
        this.slots.writeTo(inventory);
        inventory.setSelectedSlot(this.selected);
    }

    public PlayerInventory withSlots(HeldSlots slots) {
        return new PlayerInventory(slots, this.selected);
    }

    public PlayerInventory withSelected(int selected) {
        return new PlayerInventory(this.slots, selected);
    }

    public @Nullable HeldStack mainHand() {
        return this.slots.get(this.selected);
    }

    public @Nullable HeldStack offhand() {
        return this.slots.get(Inventory.SLOT_OFFHAND);
    }

    /**
     * Fills slots in the order of {@link Inventory#add}: those with the same item, the hands first, and then empty
     * ones, which the offhand isn't one of.
     */
    SlotFill insert(HeldStack stack) {
        SlotFill fill = new SlotFill(this.slots, stack);
        if (!stack.item().isDamaged()) {
            fill.merge(this.selected);
            fill.merge(Inventory.SLOT_OFFHAND);
            for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
                fill.merge(i);
            }
        }
        for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
            fill.place(i);
        }
        return fill;
    }
}
