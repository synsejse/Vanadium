package com.synsenetwork.vanadium.structure;

import net.minecraft.world.level.levelgen.structure.StructurePiece;

/** Vanilla's random choice of wall blocks, which remembers the block it has chosen last. */
public interface BlockSelectorAccess {
    /** One that chooses in the same way and shares nothing that changes. Any thread. */
    StructurePiece.BlockSelector vanadium$copy();
}
