package com.synsenetwork.vanadium.menu;

import org.jspecify.annotations.Nullable;

/** A play connection's handler of clicks and selections in menus. Server thread. */
public interface MenuPacketsAccess {
    /** Whose result the next click or selection that vanilla handles gets in place of its own work, or null. */
    void vanadium$setLandingClick(@Nullable LandingClick click);
}
