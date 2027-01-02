package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.menu.SlotChange;
import net.minecraft.world.item.Item;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** One step's private view of what the player has. Belongs to one turn. */
final class TradeDraft {
    private final List<SlotChange> changes = new ArrayList<>();
    private HeldSlots slots;

    TradeDraft(HeldSlots slots) {
        this.slots = slots;
    }

    HeldSlots slots() {
        return this.slots;
    }

    /** All but what {@link #pay} did. */
    List<SlotChange> changes() {
        return this.changes;
    }

    @Nullable HeldStack get(int slot) {
        return this.slots.get(slot);
    }

    /** @param stack null to empty the slot */
    void set(int slot, @Nullable HeldStack stack) {
        this.changes.add(new SlotChange(slot, this.get(slot), stack));
        this.slots = this.slots.with(slot, stack);
    }

    /** Takes this many from the slot, if any, without noting a change. */
    void pay(int slot, int count) {
        HeldStack stack = this.get(slot);
        if (stack != null && count > 0) {
            this.slots = this.slots.with(slot, without(stack, count));
        }
    }

    /**
     * Puts a stack into the inventory as {@code AbstractContainerMenu.moveItemStackTo} does, from its end on backwards:
     * first onto stacks of the same item, and the rest into an empty slot.
     *
     * @return how many have no room
     */
    int store(HeldStack stack) {
        int left = stack.count();
        int maxCount = stack.item().maxCount();
        for (int slot = TradeTable.CURSOR - 1; slot >= TradeTable.INVENTORY_START && left > 0; slot--) {
            HeldStack there = this.get(slot);
            if (there != null && there.item() == stack.item() && there.count() < maxCount) {
                int added = Math.min(left, maxCount - there.count());
                this.set(slot, there.withCount(there.count() + added));
                left -= added;
            }
        }

        // What is left is no more than a stack, so one empty slot is enough.
        for (int slot = TradeTable.CURSOR - 1; slot >= TradeTable.INVENTORY_START && left > 0; slot--) {
            if (this.get(slot) == null) {
                this.set(slot, stack.withCount(left));
                left = 0;
            }
        }
        return left;
    }

    /**
     * Fills an empty payment slot from the inventory as {@code MerchantMenu.moveFromInventoryToPaymentSlot} does. Takes
     * up to a whole stack, and only what stacks with the first that it finds.
     */
    void fillPayment(int paymentSlot, Item item) {
        for (int slot = TradeTable.INVENTORY_START; slot < TradeTable.CURSOR; slot++) {
            HeldStack there = this.get(slot);
            HeldStack payment = this.get(paymentSlot);
            if (there == null || there.item().item() != item
                    || payment != null && payment.item() != there.item()) {
                continue;
            }

            int paid = payment == null ? 0 : payment.count();
            int maxCount = there.item().maxCount();
            int moved = Math.min(maxCount - paid, there.count());
            this.set(slot, without(there, moved));
            this.set(paymentSlot, there.withCount(paid + moved));
            if (paid + moved >= maxCount) {
                return;
            }
        }
    }

    private static @Nullable HeldStack without(HeldStack stack, int count) {
        return stack.count() == count ? null : stack.withCount(stack.count() - count);
    }
}
