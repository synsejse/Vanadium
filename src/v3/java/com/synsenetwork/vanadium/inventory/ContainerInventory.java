package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.core.BlockPos;

/**
 * What is in the container of one block. Whoever places or removes the block creates or retires it in the same plan.
 *
 * @param transferAt the game time from which a hopper can move items again, or {@link #NO_HOPPER}
 */
public record ContainerInventory(HeldSlots slots, long transferAt) {
    public static final Kind<ContainerInventory> KIND = Kind.saved(202, "container");
    public static final long NO_HOPPER = Long.MIN_VALUE;

    public static SlotKey<ContainerInventory> key(int dimension, BlockPos pos) {
        return new SlotKey<>(dimension, KIND, pos.asLong());
    }

    public boolean isHopper() {
        return this.transferAt != NO_HOPPER;
    }

    /** What vanilla saves as a hopper's {@code TransferCooldown}. */
    public int transferCooldown(long gameTime) {
        return (int) Math.max(0, this.transferAt - gameTime);
    }
}
