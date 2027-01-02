package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/** The live slots of one menu by its own numbers, with the cursor after them. Server thread. */
public final class LiveSlots {
    /** Whether an item's class leaves clicks on its stacks to the menu. A bundle's doesn't, and a mod's may not. */
    private static final ClassValue<Boolean> LEAVES_CLICKS_TO_MENU = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("overrideStackedOnOther", ItemStack.class, Slot.class, ClickAction.class,
                                Player.class).getDeclaringClass() == Item.class
                        && type.getMethod("overrideOtherStackedOnMe", ItemStack.class, ItemStack.class, Slot.class,
                                ClickAction.class, Player.class, SlotAccess.class).getDeclaringClass() == Item.class;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("items no longer hear of clicks on them as they did", e);
            }
        }
    };

    private final AbstractContainerMenu menu;
    private final ItemIdentities identities;

    public LiveSlots(AbstractContainerMenu menu, ItemIdentities identities) {
        this.menu = menu;
        this.identities = identities;
    }

    public ItemStack get(int slot) {
        return slot == this.menu.slots.size() ? this.menu.getCarried() : this.menu.getSlot(slot).getItem();
    }

    public boolean leavesClicksToMenu(int slot) {
        return LEAVES_CLICKS_TO_MENU.get(this.get(slot).getItem().getClass());
    }

    /** @param stack null for an empty slot */
    public boolean isExactly(int slot, @Nullable HeldStack stack) {
        ItemStack live = this.get(slot);
        if (stack == null || live.isEmpty()) {
            return stack == null && live.isEmpty();
        }
        return live.getCount() == stack.count() && live.getItem() == stack.item().item()
                && live.getComponentsPatch().equals(stack.item().components());
    }

    /** A copy of what is there. Null if the slot is empty. */
    public @Nullable HeldStack hold(int slot) {
        return this.identities.hold(this.get(slot));
    }

    /** Keeps the stack that is there if only its count changes, as vanilla does. */
    public void set(SlotChange change) {
        HeldStack before = change.before();
        HeldStack after = change.after();
        ItemStack live = this.get(change.slot());
        boolean sameItem = before != null && after != null && before.item() == after.item();
        if (sameItem) {
            live.setCount(after.count());
        }

        if (change.slot() == this.menu.slots.size()) {
            if (!sameItem) {
                this.menu.setCarried(after == null ? ItemStack.EMPTY : after.toItemStack());
            }
        } else if (sameItem) {
            this.menu.getSlot(change.slot()).setChanged();
        } else {
            this.menu.getSlot(change.slot()).setByPlayer(after == null ? ItemStack.EMPTY : after.toItemStack());
        }
    }
}
