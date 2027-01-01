package com.synsenetwork.vanadium.mixin.server.commands;

import com.google.common.base.Stopwatch;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.locate.AsyncLocate;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.server.commands.LocateCommand;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Optional;

/**
 * Searches for {@code /locate} in the background ({@link AsyncLocate}). Vanilla searches on the server thread, and
 * everybody waits for it.
 */
@Mixin(LocateCommand.class)
public abstract class LocateCommandMixin {
    @Shadow
    @Final
    private static DynamicCommandExceptionType ERROR_STRUCTURE_INVALID;

    @Shadow
    @Final
    private static DynamicCommandExceptionType ERROR_STRUCTURE_NOT_FOUND;

    @Shadow
    @Final
    private static DynamicCommandExceptionType ERROR_BIOME_NOT_FOUND;

    @Shadow
    @Final
    private static DynamicCommandExceptionType ERROR_POI_NOT_FOUND;

    @Shadow
    private static Optional<? extends HolderSet.ListBacked<Structure>> getHolders(
            ResourceOrTagKeyArgument.Result<Structure> structure, Registry<Structure> registry) {
        throw new AssertionError();
    }

    @WrapMethod(method = "locateStructure")
    private static int vanadium$locateStructureAsync(CommandSourceStack source,
            ResourceOrTagKeyArgument.Result<Structure> structure, Operation<Integer> original)
            throws CommandSyntaxException {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.asyncLocate().isEnabled()) {
            return original.call(source, structure);
        }

        ServerLevel level = source.getLevel();
        Registry<Structure> registry = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        HolderSet<Structure> holderSet = getHolders(structure, registry)
                .orElseThrow(() -> ERROR_STRUCTURE_INVALID.create(structure.asPrintable()));
        BlockPos origin = BlockPos.containing(source.getPosition());
        Stopwatch stopwatch = Stopwatch.createStarted(Util.TICKER);
        vanadium.asyncLocate().locate(
                "structure " + structure.asPrintable(),
                () -> {
                    Pair<BlockPos, Holder<Structure>> pair = level.getChunkSource().getGenerator()
                            .findNearestMapStructure(level, holderSet, origin,
                                    LocateCommand.MAX_STRUCTURE_SEARCH_RADIUS, false);
                    stopwatch.stop();
                    return pair;
                },
                pair -> {
                    if (pair == null) {
                        vanadium$sendNotFound(source, ERROR_STRUCTURE_NOT_FOUND, structure.asPrintable());
                    } else {
                        LocateCommand.showLocateResult(source, structure, origin, pair,
                                "commands.locate.structure.success", false, stopwatch.elapsed());
                    }
                });
        return 1;
    }

    @WrapMethod(method = "locateBiome")
    private static int vanadium$locateBiomeAsync(CommandSourceStack source,
            ResourceOrTagArgument.Result<Biome> biome, Operation<Integer> original) throws CommandSyntaxException {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.asyncLocate().isEnabled()) {
            return original.call(source, biome);
        }

        ServerLevel level = source.getLevel();
        BlockPos origin = BlockPos.containing(source.getPosition());
        Stopwatch stopwatch = Stopwatch.createStarted(Util.TICKER);
        vanadium.asyncLocate().locate(
                "biome " + biome.asPrintable(),
                () -> {
                    Pair<BlockPos, Holder<Biome>> pair = level.findClosestBiome3d(biome, origin,
                            LocateCommand.MAX_BIOME_SEARCH_RADIUS, LocateCommand.BIOME_SAMPLE_RESOLUTION_HORIZONTAL,
                            LocateCommand.BIOME_SAMPLE_RESOLUTION_VERTICAL);
                    stopwatch.stop();
                    return pair;
                },
                pair -> {
                    if (pair == null) {
                        vanadium$sendNotFound(source, ERROR_BIOME_NOT_FOUND, biome.asPrintable());
                    } else {
                        LocateCommand.showLocateResult(source, biome, origin, pair,
                                "commands.locate.biome.success", true, stopwatch.elapsed());
                    }
                });
        return 1;
    }

    @WrapMethod(method = "locatePoi")
    private static int vanadium$locatePoiAsync(CommandSourceStack source,
            ResourceOrTagArgument.Result<PoiType> poi, Operation<Integer> original) throws CommandSyntaxException {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.asyncLocate().isEnabled()) {
            return original.call(source, poi);
        }

        ServerLevel level = source.getLevel();
        BlockPos origin = BlockPos.containing(source.getPosition());
        Stopwatch stopwatch = Stopwatch.createStarted(Util.TICKER);
        vanadium.asyncLocate().locate(
                "poi " + poi.asPrintable(),
                () -> {
                    Optional<Pair<Holder<PoiType>, BlockPos>> found = level.getPoiManager()
                            .findClosestWithType(poi, origin, LocateCommand.POI_SEARCH_RADIUS,
                                    PoiManager.Occupancy.ANY);
                    stopwatch.stop();
                    return found;
                },
                found -> {
                    if (found.isEmpty()) {
                        vanadium$sendNotFound(source, ERROR_POI_NOT_FOUND, poi.asPrintable());
                    } else {
                        LocateCommand.showLocateResult(source, poi, origin, found.get().swap(),
                                "commands.locate.poi.success", false, stopwatch.elapsed());
                    }
                });
        return 1;
    }

    @Unique
    private static void vanadium$sendNotFound(CommandSourceStack source, DynamicCommandExceptionType error,
                                              String printable) {
        source.sendFailure(ComponentUtils.fromMessage(error.create(printable).getRawMessage()));
    }
}
