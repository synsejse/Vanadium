package com.synsenetwork.vanadium.inventory;

import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/** The slots of a player or a container, numbered as in vanilla. Nobody changes them: a change is a copy. */
public final class HeldSlots {
    /** As many as a container can have, which bounds the work of a turn and what it copies: a large chest's. */
    public static final int MAX_SIZE = 54;

    private final @Nullable HeldStack[] stacks;

    /** @param stacks the caller gives it away */
    HeldSlots(@Nullable HeldStack[] stacks) {
        if (stacks.length > MAX_SIZE) {
            throw new IllegalArgumentException(stacks.length + " slots, more than " + MAX_SIZE);
        }
        this.stacks = stacks;
    }

    public static HeldSlots empty(int size) {
        return new HeldSlots(new HeldStack[size]);
    }

    /** What is in vanilla's container. The thread that owns it; a container with a loot table fills itself. */
    public static HeldSlots of(Container container, ItemIdentities identities) {
        HeldStack[] stacks = new HeldStack[container.getContainerSize()];
        for (int i = 0; i < stacks.length; i++) {
            stacks[i] = identities.hold(container.getItem(i));
        }
        return new HeldSlots(stacks);
    }

    /** Replaces what is in vanilla's container of the same size. The thread that owns it. */
    public void writeTo(Container container) {
        if (container.getContainerSize() != this.stacks.length) {
            throw new IllegalArgumentException(this.stacks.length + " slots for a container with "
                    + container.getContainerSize());
        }

        for (int i = 0; i < this.stacks.length; i++) {
            HeldStack stack = this.stacks[i];
            container.setItem(i, stack == null ? ItemStack.EMPTY : stack.toItemStack());
        }
    }

    public int size() {
        return this.stacks.length;
    }

    /** Null if the slot is empty. */
    public @Nullable HeldStack get(int slot) {
        return this.stacks[slot];
    }

    public boolean isEmpty() {
        for (HeldStack stack : this.stacks) {
            if (stack != null) {
                return false;
            }
        }
        return true;
    }

    /** @param stack null to empty the slot */
    public HeldSlots with(int slot, @Nullable HeldStack stack) {
        HeldStack[] changed = this.copyStacks();
        changed[slot] = stack;
        return new HeldSlots(changed);
    }

    @Nullable HeldStack[] copyStacks() {
        return this.stacks.clone();
    }
}
