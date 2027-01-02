package com.synsenetwork.vanadium.mixin.server.commands;

import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.locate.LocateRequests;
import com.synsenetwork.vanadium.locate.LocateRequestsAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.core.HolderSet;
import net.minecraft.server.commands.LocateCommand;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vanilla searches while the tick waits. {@link LocateRequests} takes what may be answered later. The 0 that is
 * returned for it reaches nobody: only a command without a result callback is taken.
 */
@Mixin(LocateCommand.class)
public abstract class LocateCommandMixin {
    /** Once vanilla has found the structures in the registry, and an unknown one has ended the command. */
    @Inject(method = "locateStructure", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/ChunkGenerator;findNearestMapStructure("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/HolderSet;"
                    + "Lnet/minecraft/core/BlockPos;IZ)Lcom/mojang/datafixers/util/Pair;"), cancellable = true)
    private static void vanadium$searchStructure(CommandSourceStack source,
                                                 ResourceOrTagKeyArgument.Result<Structure> target,
                                                 CallbackInfoReturnable<Integer> cir,
                                                 @Local HolderSet<Structure> wanted) {
        if (vanadium$requests(source).takeStructure(source, target, wanted)) {
            cir.setReturnValue(0);
        }
    }

    @Inject(method = "locateBiome", at = @At("HEAD"), cancellable = true)
    private static void vanadium$searchBiome(CommandSourceStack source, ResourceOrTagArgument.Result<Biome> target,
                                             CallbackInfoReturnable<Integer> cir) {
        if (vanadium$requests(source).takeBiome(source, target)) {
            cir.setReturnValue(0);
        }
    }

    @Inject(method = "locatePoi", at = @At("HEAD"), cancellable = true)
    private static void vanadium$searchPoi(CommandSourceStack source, ResourceOrTagArgument.Result<PoiType> target,
                                           CallbackInfoReturnable<Integer> cir) {
        if (vanadium$requests(source).takePoi(source, target)) {
            cir.setReturnValue(0);
        }
    }

    @Unique
    private static LocateRequests vanadium$requests(CommandSourceStack source) {
        return ((LocateRequestsAccess) source.getServer()).vanadium$locateRequests();
    }
}
