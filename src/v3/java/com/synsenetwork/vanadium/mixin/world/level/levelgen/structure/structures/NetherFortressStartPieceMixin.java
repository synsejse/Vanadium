package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.synsenetwork.vanadium.structure.PieceWeightAccess;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressPieces;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * The bridge and castle weights are templates. Only the copies in each fortress count its pieces.
 */
@Mixin(NetherFortressPieces.StartPiece.class)
public abstract class NetherFortressStartPieceMixin {
    @WrapWithCondition(method = "<init>(Lnet/minecraft/util/RandomSource;II)V", require = 2,
            at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
                    target = "Lnet/minecraft/world/level/levelgen/structure/structures/"
                            + "NetherFortressPieces$PieceWeight;placeCount:I"))
    private boolean vanadium$leaveTemplateAlone(@Coerce Object weight, int count) {
        return false;
    }

    @ModifyArg(method = "<init>(Lnet/minecraft/util/RandomSource;II)V", require = 2, at = @At(value = "INVOKE",
            target = "Ljava/util/List;add(Ljava/lang/Object;)Z"))
    private Object vanadium$copyWeight(Object weight) {
        return ((PieceWeightAccess) weight).vanadium$copy();
    }
}
