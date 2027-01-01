package com.synsenetwork.vanadium.travel;

import org.jspecify.annotations.Nullable;

/** The {@link DragonArena} of a dragon fight. */
public interface DragonArenaAccess {
    /** Null until the fight has its level. */
    @Nullable DragonArena vanadium$arena();
}
