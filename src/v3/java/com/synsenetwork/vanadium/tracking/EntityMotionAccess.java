package com.synsenetwork.vanadium.tracking;

import org.jspecify.annotations.Nullable;

/** An entity's {@link EntityMotion}, which only {@link EntityMotion#of} sets. Server thread. */
public interface EntityMotionAccess {
    /** Null if nobody has asked for it yet. */
    @Nullable EntityMotion vanadium$motion();

    void vanadium$setMotion(EntityMotion motion);
}
