package com.synsenetwork.vanadium.inventory;

import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Turns vanilla's stacks into {@link HeldStack}s, with one {@link ItemIdentity} for all that stack with each other.
 * Each server has one of its own. It holds the identities weakly: one goes when the last stack, receipt or open save
 * cut that has it is gone.
 *
 * <p>Belongs to the boundary with vanilla, not to a worker's turn: it compares components. Any thread can use it for a
 * stack that nobody changes meanwhile.
 */
public final class ItemIdentities {
    private final Interner<ItemIdentity> identities = Interners.newWeakInterner();

    /** The stack as it is, or null if it is empty. Later changes to {@code stack} don't show. */
    public @Nullable HeldStack hold(ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }
        return new HeldStack(this.identities.intern(new ItemIdentity(stack)), stack.getCount());
    }
}
