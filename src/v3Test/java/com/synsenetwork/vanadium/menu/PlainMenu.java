package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/** A chest's menu on plain arrays, in place of the live one. Two menus can share an array, as they do a container. */
final class PlainMenu {
    private static final int DIRT_MAX = 64;
    private static final int PEARL_MAX = 16;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        bind(Items.DIRT, DIRT_MAX);
        bind(Items.ENDER_PEARL, PEARL_MAX);
    }

    private static final ItemIdentities IDENTITIES = new ItemIdentities();

    /** The containers and then what the player has. */
    final List<HeldStack[]> parts;

    PlainMenu(HeldStack[]... parts) {
        this.parts = List.of(parts);
    }

    @SuppressWarnings("deprecation")
    private static void bind(Item item, int maxCount) {
        item.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, maxCount).build());
    }

    /** Of up to 64. */
    static HeldStack dirt(int count) {
        return IDENTITIES.hold(new ItemStack(Items.DIRT, count));
    }

    /** Of up to 16. */
    static HeldStack pearls(int count) {
        return IDENTITIES.hold(new ItemStack(Items.ENDER_PEARL, count));
    }

    static HeldStack[] emptyContainer() {
        return new HeldStack[MenuPart.CONTAINER_SLOTS];
    }

    static HeldStack[] emptyPlayer() {
        return new HeldStack[MenuPart.PLAYER_SLOTS];
    }

    /** How many of an item the slots have. */
    static int count(HeldStack[] slots, HeldStack like) {
        int count = 0;
        for (HeldStack stack : slots) {
            if (stack != null && stack.item() == like.item()) {
                count += stack.count();
            }
        }
        return count;
    }

    /** The containers, as {@link PublishedMenus} wants them. */
    List<HeldStack[]> containers() {
        return this.parts.subList(0, this.parts.size() - 1);
    }

    int cursor() {
        return MenuPart.firstSlot(this.parts.size() - 1) + MenuPart.INVENTORY_SLOTS;
    }

    @Nullable HeldStack get(int slot) {
        int part = MenuPart.indexOf(slot, this.parts.size());
        return this.parts.get(part)[slot - MenuPart.firstSlot(part)];
    }

    void set(int slot, @Nullable HeldStack stack) {
        int part = MenuPart.indexOf(slot, this.parts.size());
        this.parts.get(part)[slot - MenuPart.firstSlot(part)] = stack;
    }

    /** As {@link MenuHost} has it. */
    boolean isExactly(int slot, @Nullable HeldStack stack) {
        return Objects.equals(this.get(slot), stack);
    }

    /** As {@link MenuHost} has it. */
    boolean hasRoomFor(int slot, ItemIdentity item) {
        HeldStack there = this.get(slot);
        return there != null && there.item() == item && there.count() < item.maxCount();
    }

    /** Does at once what vanilla would. */
    void click(MenuClick click) {
        for (SlotChange change : this.decide(click).changes()) {
            this.set(change.slot(), change.after());
        }
    }

    /** What a turn would make of the click. Changes nothing. */
    ClickResult decide(MenuClick click) {
        HeldSlots[] held = new HeldSlots[this.parts.size()];
        for (int i = 0; i < held.length; i++) {
            HeldStack[] stacks = this.parts.get(i);
            held[i] = HeldSlots.empty(stacks.length);
            for (int slot = 0; slot < stacks.length; slot++) {
                held[i] = held[i].with(slot, stacks[slot]);
            }
        }

        MenuDraft draft = new MenuDraft(held);
        ClickRules.apply(click, draft);
        return new ClickResult(draft.changes(), draft.search(), new long[held.length]);
    }
}
