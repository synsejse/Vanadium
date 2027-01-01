package com.synsenetwork.vanadium.menu;

import org.jspecify.annotations.Nullable;

/**
 * One click on its way from the host to the viewer's turn and back. The host ends it exactly once, when it takes it out
 * of {@link ViewerTurn#open}. What the turn publishes after that goes nowhere.
 */
final class OpenClick {
    final MenuClick click;

    /** Nobody changes the array. A turn only uses the slots of the parts, which are final. */
    final MenuPart[] parts;

    /** When it came, in {@link PublishedMenus}' count. */
    final long openedTick;
    final MenuGate gate;

    /** The host's alone. */
    final MenuHost host;

    /** Written once by the turn, after it was published. */
    volatile @Nullable ClickResult result;

    OpenClick(MenuClick click, MenuPart[] parts, long openedTick, MenuGate gate, MenuHost host) {
        this.click = click;
        this.parts = parts;
        this.openedTick = openedTick;
        this.gate = gate;
        this.host = host;
    }

    /** Host. Whether what is published of the menu no longer leads to the live slots. */
    boolean isBroken() {
        for (MenuPart part : this.parts) {
            if (part.broken) {
                return true;
            }
        }
        return false;
    }

    /**
     * Host. Whether all that it was decided on top of has ended. That also counts after one of those went to vanilla,
     * so that the others follow it in the order in which they were published. Undecided, it is due once it is broken.
     */
    boolean isDue() {
        ClickResult result = this.result;
        if (result == null) {
            return this.isBroken();
        }
        for (int i = 0; i < this.parts.length; i++) {
            if (result.revisions()[i] > this.parts[i].revision) {
                return false;
            }
        }
        return true;
    }
}
