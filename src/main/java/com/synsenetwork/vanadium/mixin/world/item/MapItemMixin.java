package com.synsenetwork.vanadium.mixin.world.item;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.chunk.AsyncTasks;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Allows {@link AsyncTasks#prepareExplorationMap} to render the 128x128 biome preview directly onto an
 * unpublished {@link MapItemSavedData} off the server thread using vanilla's own outline math.
 */
@Mixin(MapItem.class)
public abstract class MapItemMixin {
    @WrapOperation(method = "renderBiomePreviewMap", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/MapItem;getSavedData(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;"))
    private static MapItemSavedData vanadium$useOffThreadPreviewTarget(ItemStack stack, Level level,
            Operation<MapItemSavedData> original) {
        MapItemSavedData target = AsyncTasks.consumePreviewTarget();
        if (target != null) return target;
        return original.call(stack, level);
    }
}
