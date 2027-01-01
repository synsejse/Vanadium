package com.synsenetwork.vanadium.combat;

import org.jspecify.annotations.Nullable;

/** What a strike needs of the living entity that it hits. Server thread. */
public interface StruckEntityAccess {
    /** How hard it was hit last, before its armour. */
    float vanadium$lastHurt();

    /** What hurts it from now on, or null once that is over. */
    void vanadium$setLandingBlow(@Nullable LandingBlow blow);
}
