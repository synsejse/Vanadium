package com.synsenetwork.vanadium.mixin.world.level.storage.loot.functions;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.locate.ExplorerMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.saveddata.maps.MapDecorationType;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.functions.ExplorationMapFunction;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Runs explorer-map structure searches asynchronously for both loot chests and cartographer trades.
 * A {@link MapId} is allocated immediately so copies taken before the search finishes receive the
 * biome preview and target decoration once the destination resolves.
 */
@Mixin(ExplorationMapFunction.class)
public abstract class ExplorationMapFunctionMixin {
    @Shadow
    @Final
    private HolderSet<Structure> destination;

    @Shadow
    @Final
    private Holder<MapDecorationType> mapDecoration;

    @Shadow
    @Final
    private byte zoom;

    @Shadow
    @Final
    private int searchRadius;

    @Shadow
    @Final
    private boolean skipKnownStructures;

    @Shadow
    private void claimStructureAt(ServerLevel level, BlockPos pos) {
        throw new AssertionError();
    }

    @WrapMethod(method = "run")
    private ItemStack vanadium$runAsync(ItemStack stack, LootContext context, Operation<ItemStack> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.asyncLocate().isEnabled()) {
            return original.call(stack, context);
        }
        if (stack.isEmpty()) {
            return stack;
        }

        Vec3 origin = context.getOptional(LootContextParams.ORIGIN);
        if (origin == null) {
            return stack;
        }

        ServerLevel level = context.getLevel();
        BlockPos originPos = BlockPos.containing(origin);
        if (this.skipKnownStructures) {
            this.claimStructureAt(level, originPos);
        }
        MapItem.applyNewSavedData(level, stack, originPos.getX(), originPos.getZ(), this.zoom, true, true);
        MapId mapId = stack.get(DataComponents.MAP_ID);
        if (mapId == null) {
            return stack;
        }

        vanadium.asyncLocate().locate(
                "explorer map",
                () -> {
                    BlockPos target = level.findNearestMapStructure(this.destination, originPos, this.searchRadius,
                            this.skipKnownStructures);
                    return target == null ? null : ExplorerMap.draw(level, target, this.zoom);
                },
                map -> {
                    if (map == null) {
                        ExplorerMap.discard(stack, mapId);
                    } else {
                        map.install(level, stack, mapId, this.mapDecoration);
                    }
                });
        return stack;
    }
}
