package com.synsenetwork.vanadium.trade;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.List;

/**
 * Whether the inventory has room for a whole result that is taken with shift. Vanilla trades as soon as a part of it
 * fits, and the rest is lost. {@link TradeRules} plan whole results only, and this keeps vanilla's own code to them
 * wherever that does the trade. Server thread.
 */
public final class ResultRoom {
    private ResultRoom() {
    }

    /** Then nothing may be paid or handed out. */
    public static boolean fitsOnlyInPart(MerchantMenu menu) {
        ItemStack result = menu.getSlot(TradeTable.RESULT).getItem();
        int room = of(result, menu.slots.subList(TradeTable.INVENTORY_START, TradeTable.CURSOR));
        // Without any room vanilla's client and server do nothing either.
        return room > 0 && room < result.getCount();
    }

    /**
     * Sends the stock and the experience that the merchant really has. Vanilla's client has counted a trade when a part
     * of the result fits. Its slots are corrected after the click.
     */
    public static void correctClient(MerchantMenu menu, AbstractVillager merchant, ServerPlayer player) {
        int level = merchant instanceof Villager villager ? villager.getVillagerData().level() : 1;
        player.sendMerchantOffers(menu.containerId, merchant.getOffers(), level, merchant.getVillagerXp(),
                merchant.showProgressBar(), merchant.canRestock());
    }

    /**
     * How many of these items {@code AbstractContainerMenu.moveItemStackTo} has room for, from the last slot on
     * backwards: on stacks of the same item, and in one empty slot.
     */
    static int of(ItemStack result, List<Slot> slots) {
        int onStacks = 0;
        int inEmptySlot = 0;
        for (int i = slots.size() - 1; i >= 0; i--) {
            Slot slot = slots.get(i);
            ItemStack there = slot.getItem();
            if (there.isEmpty()) {
                if (inEmptySlot == 0 && slot.mayPlace(result)) {
                    inEmptySlot = slot.getMaxStackSize(result);
                }
            } else if (result.isStackable() && ItemStack.isSameItemSameComponents(result, there)) {
                onStacks += Math.max(0, slot.getMaxStackSize(there) - there.getCount());
            }
        }
        return onStacks + inEmptySlot;
    }
}
