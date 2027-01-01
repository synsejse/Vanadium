package com.synsenetwork.vanadium.menu;

/**
 * A click that a turn can work out.
 *
 * @param slot the menu's number of the clicked slot
 */
record MenuClick(int slot, Kind kind) {
    enum Kind {
        /** Takes or places a whole stack, or swaps it with the one on the cursor. */
        PRIMARY,
        /** Takes half a stack or places one item. Swaps, too, where the two don't stack. */
        SECONDARY,
        /** With shift, from the container to the player or back. */
        QUICK_MOVE
    }

    /** Whether it depends on that part of a menu. The player's own part, the last one, has the cursor. */
    boolean touches(int part, int parts) {
        return this.kind == Kind.QUICK_MOVE || part == parts - 1 || part == MenuPart.indexOf(this.slot, parts);
    }
}
