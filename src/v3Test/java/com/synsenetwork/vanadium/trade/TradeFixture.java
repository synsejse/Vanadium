package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;

/** Stacks, offers and menus for the tests, without a world. */
final class TradeFixture {
    static final int STACK = 64;

    /** Of the inventory. */
    static final int LAST_SLOT = TradeTable.CURSOR - 1;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        bind(Items.EMERALD);
        bind(Items.BREAD);
        bind(Items.BOOK);
        bind(Items.DIRT);
    }

    private static final ItemIdentities IDENTITIES = new ItemIdentities();

    private TradeFixture() {
    }

    @SuppressWarnings("deprecation")
    private static void bind(Item item) {
        item.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, STACK).build());
    }

    static HeldStack emeralds(int count) {
        return IDENTITIES.hold(new ItemStack(Items.EMERALD, count));
    }

    static HeldStack bread(int count) {
        return IDENTITIES.hold(new ItemStack(Items.BREAD, count));
    }

    static HeldStack books(int count) {
        return IDENTITIES.hold(new ItemStack(Items.BOOK, count));
    }

    static HeldStack dirt(int count) {
        return IDENTITIES.hold(new ItemStack(Items.DIRT, count));
    }

    /** So many emeralds for some bread. */
    static TradeOffer breadOffer(int price, int count, int uses, int maxUses) {
        return new TradeOffer(Items.EMERALD, price, null, 0, bread(count), uses, maxUses);
    }

    /** Emeralds and one book for some dirt. */
    static TradeOffer dirtOffer(int price, int maxUses) {
        return new TradeOffer(Items.EMERALD, price, Items.BOOK, 1, dirt(1), 0, maxUses);
    }

    static TradeTable emptyTable() {
        return new TradeTable(HeldSlots.empty(TradeTable.SIZE), 0);
    }

    static TradeTable with(TradeTable table, int slot, @Nullable HeldStack stack) {
        return new TradeTable(table.slots().with(slot, stack), table.selected());
    }

    /** Fills all empty slots of the inventory. */
    static TradeTable filled(TradeTable table, HeldStack stack) {
        TradeTable filled = table;
        for (int slot = TradeTable.INVENTORY_START; slot < TradeTable.CURSOR; slot++) {
            if (filled.get(slot) == null) {
                filled = with(filled, slot, stack);
            }
        }
        return filled;
    }

    /** With the payment and the cursor. */
    static int count(TradeTable table, HeldStack like) {
        int count = 0;
        for (int slot = 0; slot < TradeTable.SIZE; slot++) {
            HeldStack stack = table.get(slot);
            if (stack != null && stack.item() == like.item()) {
                count += stack.count();
            }
        }
        return count;
    }
}
