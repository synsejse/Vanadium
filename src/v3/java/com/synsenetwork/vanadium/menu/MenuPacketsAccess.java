package com.synsenetwork.vanadium.menu;

import org.jspecify.annotations.Nullable;

/** A play connection's handler of clicks in menus. Server thread. */
public interface MenuPacketsAccess {
    /** Whose result the next click that vanilla handles gets in place of its own work, or null for none. */
    void vanadium$setLandingClick(@Nullable LiveClick click);
}
