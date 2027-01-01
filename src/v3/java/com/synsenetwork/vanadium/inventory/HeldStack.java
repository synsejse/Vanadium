package com.synsenetwork.vanadium.inventory;

import net.minecraft.world.item.ItemStack;

/** Some of an item, in a slot or on the ground. An empty slot has null instead. {@link ItemIdentities} makes them. */
public record HeldStack(ItemIdentity item, int count) {
    public HeldStack {
        if (count < 1) {
            throw new IllegalArgumentException("a stack of " + count);
        }
    }

    public HeldStack withCount(int count) {
        return new HeldStack(this.item, count);
    }

    /** A stack of its own for vanilla's code. Not for a worker's turn. */
    public ItemStack toItemStack() {
        return this.item.toItemStack(this.count);
    }
}
