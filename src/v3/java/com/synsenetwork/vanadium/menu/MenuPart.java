package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Slot;
import org.jspecify.annotations.Nullable;

/**
 * Some slots of a menu that are published together: one block's container, which all its viewers share, or what one
 * player has in the menu. A menu has its containers first and the player's part last. The host's, except what is final.
 *
 * <p>A part that went wrong is replaced by another one in a slot of its own. So a turn that is late finds nothing in
 * this one and can't change what came after it.
 */
final class MenuPart {
    static final Kind<HeldSlots> KIND = Kind.inMemory(240, "menu slots");

    /** As many as a single chest and a barrel have. A double chest is two containers. */
    static final int CONTAINER_SLOTS = 27;

    /** The player's in the menu: the main inventory and the hotbar behind it. */
    static final int INVENTORY_SLOTS = 36;

    /** With the cursor, which comes last. */
    static final int PLAYER_SLOTS = INVENTORY_SLOTS + 1;

    final Slot<HeldSlots> slot;
    final int size;

    /** The live container, or null for a player's part. */
    final @Nullable Object container;

    /** Menus that show it. */
    int viewers;

    /** Clicks that haven't ended in menus that show it. */
    int open;

    /**
     * The published one whose click was the last to end. The live slots are as it has them, unless the part is
     * {@link #broken} or something else has changed them.
     */
    long revision;

    /** What is published went another way than the live slots, or nobody shows it any more. */
    boolean broken;

    MenuPart(Slot<HeldSlots> slot, int size, @Nullable Object container) {
        this.slot = slot;
        this.size = size;
        this.container = container;
    }

    /** Which part of a menu with so many parts has the slot. */
    static int indexOf(int slot, int parts) {
        return Math.min(slot / CONTAINER_SLOTS, parts - 1);
    }

    /** The menu's number of a part's first slot. */
    static int firstSlot(int part) {
        return part * CONTAINER_SLOTS;
    }
}
