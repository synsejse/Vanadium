package com.synsenetwork.vanadium.inventory;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * An item with exactly these components, without a count. {@link ItemIdentities} has one object for each, so a worker
 * tells two apart with {@code ==} and never compares or reads components. Any thread.
 */
public final class ItemIdentity {
    private final Holder<Item> item;

    /** What differs from the item's own components. Vanilla never changes the map or the values behind it. */
    private final DataComponentPatch components;
    private final int maxCount;
    private final boolean damaged;
    private final int hash;

    /** Server thread, or whoever else may read the stack. */
    ItemIdentity(ItemStack stack) {
        this.item = stack.typeHolder();
        this.components = stack.getComponentsPatch();
        this.maxCount = stack.getMaxStackSize();
        this.damaged = stack.isDamaged();
        this.hash = 31 * stack.getItem().hashCode() + this.components.hashCode();
    }

    public Item item() {
        return this.item.value();
    }

    public DataComponentPatch components() {
        return this.components;
    }

    /** How many fit into one slot. */
    public int maxCount() {
        return this.maxCount;
    }

    /** Whether a player's inventory keeps it apart from others like it, as vanilla does with worn tools. */
    boolean isDamaged() {
        return this.damaged;
    }

    /** A stack of its own for vanilla's code. */
    ItemStack toItemStack(int count) {
        return new ItemStack(this.item, count, this.components);
    }

    /** By value, for {@link ItemIdentities}. */
    @Override
    public boolean equals(Object object) {
        return this == object || object instanceof ItemIdentity other && this.hash == other.hash
                && this.item() == other.item() && this.components.equals(other.components);
    }

    @Override
    public int hashCode() {
        return this.hash;
    }

    @Override
    public String toString() {
        return this.item() + " " + this.components;
    }
}
