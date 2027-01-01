package com.synsenetwork.vanadium.fill;

import net.minecraft.server.commands.FillCommand;

/** The two steps of a mode of {@code /fill}, such as {@code hollow}, whose own class is private. */
public interface FillModeAccess {
    /** Goes first, and can change the block by itself. */
    FillCommand.Affector vanadium$affector();

    /** Chooses the block for a position, or null for none. */
    FillCommand.Filter vanadium$filter();
}
