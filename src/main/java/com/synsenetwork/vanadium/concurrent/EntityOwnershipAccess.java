package com.synsenetwork.vanadium.concurrent;

import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/** Per-entity state for {@link EntityOwnership}, implemented on {@code Entity} by {@code EntityMixin}. */
public interface EntityOwnershipAccess {
    /** Held by whoever may change this entity's vehicle tree during a flat entity wave. */
    OwnerLocks.Lock vanadium$tickLock();

    /** Pushes from other entities' ticks that this entity has not applied yet. */
    PushInbox vanadium$pushInbox();

    /** Pushes this entity, which the caller owns, without having it sent to clients before its next regular update. */
    void vanadium$pushQuietly(double x, double y, double z);

    /** Consecutive flat-wave ticks of this entity that ended in an error. */
    int vanadium$failedTicks();

    void vanadium$setFailedTicks(int ticks);

    /** The entity whose tick created this one, which nobody else knows then, until it is in the level. */
    @Nullable Entity vanadium$creator();

    /**
     * Whether a thread of a flat entity wave is in the middle of this entity's tick. Guarded by its vehicle tree's
     * lock.
     */
    boolean vanadium$isTicking();

    void vanadium$setTicking(boolean ticking);
}
