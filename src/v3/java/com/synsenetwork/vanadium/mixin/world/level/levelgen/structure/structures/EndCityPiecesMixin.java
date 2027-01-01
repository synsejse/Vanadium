package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.structure.EndCityShip;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.structures.EndCityPieces;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;

/** Vanilla puts a whole city together in this one call, so what belongs to one attempt begins and ends here. */
@Mixin(EndCityPieces.class)
public abstract class EndCityPiecesMixin {
    @WrapMethod(method = "startHouseTower")
    private static void vanadium$assembleWithOwnShip(StructureTemplateManager templates, BlockPos origin,
            Rotation rotation, List<StructurePiece> pieces, RandomSource random, Operation<Void> original) {
        new EndCityShip().during(() -> original.call(templates, origin, rotation, pieces, random));
    }
}
