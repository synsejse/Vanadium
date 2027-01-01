package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure;

import com.synsenetwork.vanadium.structure.BlockSelectorAccess;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.spongepowered.asm.mixin.Mixin;

/** Cloned, because the subclasses are private and have no state of their own. */
@Mixin(StructurePiece.BlockSelector.class)
public abstract class BlockSelectorMixin implements BlockSelectorAccess, Cloneable {
    @Override
    public StructurePiece.BlockSelector vanadium$copy() {
        try {
            return (StructurePiece.BlockSelector) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError("a block selector is Cloneable", e);
        }
    }
}
