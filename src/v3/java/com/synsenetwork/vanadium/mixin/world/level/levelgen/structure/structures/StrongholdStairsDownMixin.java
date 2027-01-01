package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import com.synsenetwork.vanadium.structure.StrongholdStartAccess;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The first stairs want a crossing behind them, which vanilla leaves to whichever stronghold goes on first. */
@Mixin(StrongholdPieces.StairsDown.class)
public abstract class StrongholdStairsDownMixin {
    @Redirect(method = "addChildren", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces;"
                    + "imposedPiece:Ljava/lang/Class;",
            opcode = Opcodes.PUTSTATIC))
    private void vanadium$imposeOnStart(Class<?> kind, StructurePiece start) {
        ((StrongholdStartAccess) start).vanadium$choices().impose(kind);
    }
}
