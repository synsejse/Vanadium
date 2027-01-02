package com.synsenetwork.vanadium.menu;

/** What a turn has worked out for the packet that vanilla handles now. Server thread. */
@FunctionalInterface
public interface LandingClick {
    /** In place of vanilla's own work on the menu. False if vanilla has to do it, and then nothing was touched. */
    boolean install();
}
