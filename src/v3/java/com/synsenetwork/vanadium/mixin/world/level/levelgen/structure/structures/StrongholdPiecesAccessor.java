package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/** The entries that {@link StrongholdPiecesMixin} lists once. Nobody changes them. Any thread. */
@Mixin(StrongholdPieces.class)
public interface StrongholdPiecesAccessor {
    @Accessor("currentPieces")
    static List<?> vanadium$weights() {
        throw new AssertionError("the mixin is not applied");
    }
}
