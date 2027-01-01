package com.synsenetwork.vanadium.pickup;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** What decides who may pick an item entity up, which vanilla keeps to itself. Server thread. */
public interface ItemEntityAccess {
    /** In ticks. Only at 0 can players pick it up. */
    int vanadium$pickupDelay();

    /** The only player who can, or null for anyone. */
    @Nullable UUID vanadium$target();
}
