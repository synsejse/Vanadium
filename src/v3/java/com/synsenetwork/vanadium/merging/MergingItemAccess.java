package com.synsenetwork.vanadium.merging;

import net.minecraft.world.entity.item.ItemEntity;

/** What vanilla keeps to itself of the merging of item entities. Server thread. */
public interface MergingItemAccess {
    /** Whether the item is alive, has room, and is neither endless nor kept from being picked up for good. */
    boolean vanadium$isMergable();

    /**
     * Takes what the other one has, as far as it fits, with the longer pickup delay and the lower age. The other one
     * goes if nothing is left of it. Vanilla's own merge, without its checks.
     */
    void vanadium$absorb(ItemEntity other);
}
