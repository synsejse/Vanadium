package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure;

import com.synsenetwork.vanadium.structure.BlockSelectorAccess;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * All strongholds share one block selector, and so do all jungle temples. Between choosing a block and placing it,
 * another thread can choose another one there. So each box that is filled gets a selector of its own.
 */
@Mixin(StructurePiece.class)
public abstract class StructurePieceMixin {
    @ModifyVariable(method = "generateBox(Lnet/minecraft/world/level/WorldGenLevel;"
            + "Lnet/minecraft/world/level/levelgen/structure/BoundingBox;IIIIIIZLnet/minecraft/util/RandomSource;"
            + "Lnet/minecraft/world/level/levelgen/structure/StructurePiece$BlockSelector;)V",
            at = @At("HEAD"), argsOnly = true)
    private StructurePiece.BlockSelector vanadium$copySelector(StructurePiece.BlockSelector shared) {
        return ((BlockSelectorAccess) shared).vanadium$copy();
    }
}
