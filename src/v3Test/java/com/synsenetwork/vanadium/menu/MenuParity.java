package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Random;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Random clicks in vanilla's own menu, whose slots must all end as {@link ClickRules} say. Needs a real player. */
public final class MenuParity {
    /** Of ten slots, how many have a stack at the start. */
    private static final int FILLED_OF_TEN = 7;

    private MenuParity() {
    }

    /** Server thread. Leaves random items in the player's inventory. */
    public static void compare(ServerPlayer player, long seed, int clicks) {
        Random random = new Random(seed);
        ChestMenu single = ChestMenu.threeRows(0, player.getInventory(), new SimpleContainer(27));
        Container halves = new CompoundContainer(new SimpleContainer(27), new SimpleContainer(27));
        ChestMenu both = ChestMenu.sixRows(0, player.getInventory(), halves);
        compareMenu(player, single, random, clicks, seed);
        compareMenu(player, both, random, clicks, seed);
    }

    private static void compareMenu(ServerPlayer player, ChestMenu menu, Random random, int clicks, long seed) {
        // Several that stack up to different sizes, and one that only differs in its components.
        ItemStack named = new ItemStack(Items.DIRT);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Other"));
        List<ItemStack> kinds = List.of(new ItemStack(Items.DIRT), named, new ItemStack(Items.ENDER_PEARL),
                new ItemStack(Items.IRON_SWORD));
        for (int i = 0; i < menu.slots.size(); i++) {
            ItemStack kind = kinds.get(random.nextInt(kinds.size()));
            boolean filled = random.nextInt(10) < FILLED_OF_TEN;
            menu.getSlot(i).set(filled ? kind.copyWithCount(1 + random.nextInt(kind.getMaxStackSize()))
                    : ItemStack.EMPTY);
        }

        ItemIdentities identities = new ItemIdentities();
        for (int i = 0; i < clicks; i++) {
            int slot = random.nextInt(menu.slots.size());
            MenuClick.Kind kind = MenuClick.Kind.values()[random.nextInt(MenuClick.Kind.values().length)];
            MenuClick click = new MenuClick(slot, kind);
            MenuDraft draft = draftOf(menu, identities);
            ClickRules.apply(click, draft);

            ContainerInput input = kind == MenuClick.Kind.QUICK_MOVE ? ContainerInput.QUICK_MOVE
                    : ContainerInput.PICKUP;
            menu.clicked(slot, kind == MenuClick.Kind.SECONDARY ? 1 : 0, input, player);
            checkSlots(menu, draft, identities, click + ", number " + i + " with seed " + seed);
        }
    }

    private static MenuDraft draftOf(ChestMenu menu, ItemIdentities identities) {
        int containers = menu.getRowCount() * 9 / MenuPart.CONTAINER_SLOTS;
        HeldSlots[] parts = new HeldSlots[containers + 1];
        for (int part = 0; part < parts.length; part++) {
            parts[part] = HeldSlots.empty(part < containers ? MenuPart.CONTAINER_SLOTS : MenuPart.PLAYER_SLOTS);
        }
        for (int slot = 0; slot <= menu.slots.size(); slot++) {
            int part = MenuPart.indexOf(slot, parts.length);
            parts[part] = parts[part].with(slot - MenuPart.firstSlot(part), hold(menu, slot, identities));
        }
        return new MenuDraft(parts);
    }

    private static void checkSlots(ChestMenu menu, MenuDraft draft, ItemIdentities identities, String click) {
        for (int i = 0; i <= menu.slots.size(); i++) {
            int slot = i;
            HeldStack vanilla = hold(menu, slot, identities);
            HeldStack ours = draft.get(slot);
            boolean same = vanilla == null ? ours == null : vanilla.equals(ours);
            check(same, () -> click + ": slot " + slot + " has " + ours + " instead of " + vanilla);
        }
    }

    /** The cursor comes after the slots. */
    private static @Nullable HeldStack hold(ChestMenu menu, int slot, ItemIdentities identities) {
        return identities.hold(slot == menu.slots.size() ? menu.getCarried() : menu.getSlot(slot).getItem());
    }
}
