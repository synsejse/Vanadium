package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.synsenetwork.vanadium.structure.EndCityShip;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * The bridges of all cities come from one generator ({@code TOWER_BRIDGE_GENERATOR}), whose field says whether there is
 * a ship. Cities that are assembled together would get two or none. Here the field is never written, and the attempt
 * that {@link EndCityPiecesMixin} begins answers for it. Vanilla asks and draws in the same order as before.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.structure.structures.EndCityPieces$3")
public abstract class EndCityBridgeMixin {
    @ModifyExpressionValue(method = "generate", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
            target = "Lnet/minecraft/world/level/levelgen/structure/structures/EndCityPieces$3;shipCreated:Z"))
    private boolean vanadium$hasOwnShip(boolean shared) {
        return EndCityShip.current().isCreated();
    }

    /** The reset at the beginning of a city, and its ship. */
    @WrapWithCondition(method = {"init", "generate"}, require = 2,
            at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
                    target = "Lnet/minecraft/world/level/levelgen/structure/structures/EndCityPieces$3;shipCreated:Z"))
    private boolean vanadium$keepOwnShip(@Coerce Object generator, boolean created) {
        EndCityShip.current().setCreated(created);
        return false;
    }
}
