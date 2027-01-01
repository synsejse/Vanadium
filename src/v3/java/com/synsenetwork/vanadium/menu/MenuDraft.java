package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** One click's private view of a menu, by the menu's own numbers. Belongs to one turn. */
final class MenuDraft {
    private final @Nullable HeldSlots[] parts;
    private final List<SlotChange> changes = new ArrayList<>();
    private @Nullable SlotSearch search;

    /** @param parts as they are published, or null where the click doesn't touch them. They stay as they are */
    MenuDraft(@Nullable HeldSlots[] parts) {
        this.parts = parts.clone();
    }

    /** How many slots the containers have. The player's follow. */
    int containerSlots() {
        return MenuPart.firstSlot(this.parts.length - 1);
    }

    /** Also how many slots the menu has without it. */
    int cursor() {
        return this.containerSlots() + MenuPart.INVENTORY_SLOTS;
    }

    @Nullable HeldStack get(int slot) {
        int part = MenuPart.indexOf(slot, this.parts.length);
        return this.part(part).get(slot - MenuPart.firstSlot(part));
    }

    /**
     * Once per slot. With the stack that is there, the click depends on the slot and leaves it alone.
     *
     * @param stack null to empty the slot
     */
    void set(int slot, @Nullable HeldStack stack) {
        SlotChange change = new SlotChange(slot, this.get(slot), stack);
        this.changes.add(change);
        if (change.isChange()) {
            int part = MenuPart.indexOf(slot, this.parts.length);
            this.parts[part] = this.part(part).with(slot - MenuPart.firstSlot(part), stack);
        }
    }

    /** Makes the click depend on the slots that it looked at without choosing them. */
    void noteSearch(SlotSearch search) {
        this.search = search;
    }

    /** As it is after the click. */
    HeldSlots part(int part) {
        return Objects.requireNonNull(this.parts[part], "the click doesn't touch this part");
    }

    List<SlotChange> changes() {
        return this.changes;
    }

    /** Null if the click depends on nothing but {@link #changes}. */
    @Nullable SlotSearch search() {
        return this.search;
    }
}
