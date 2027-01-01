package com.synsenetwork.vanadium.menu;

import java.util.UUID;

/**
 * Called by every turn that has worked a click out and not claimed anything yet. Only tests have one that does
 * something: it holds the turn of the viewer that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface MenuGate {
    MenuGate OPEN = _ -> {
    };

    /** On the turn's worker. Once per attempt. */
    void decided(UUID viewer);
}
