package com.synsenetwork.vanadium.mixin.world.item;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.AsyncTasks;
import com.synsenetwork.vanadium.io.MapFiles;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Maps are read, drawn and updated without holding up the tick. */
@Mixin(MapItem.class)
public abstract class MapItemMixin {
    /**
     * Allows {@link AsyncTasks#prepareExplorationMap} to render the 128x128 biome preview directly onto an
     * unpublished {@link MapItemSavedData} off the server thread using vanilla's own outline math.
     */
    @WrapOperation(method = "renderBiomePreviewMap", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/MapItem;getSavedData(Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;"))
    private static MapItemSavedData vanadium$useOffThreadPreviewTarget(ItemStack stack, Level level,
            Operation<MapItemSavedData> original) {
        MapItemSavedData target = AsyncTasks.consumePreviewTarget();
        if (target != null) {
            return target;
        }
        return original.call(stack, level);
    }

    /** As in {@code ServerPlayerMixin}: this looks at every map a player carries first. */
    @WrapOperation(method = "inventoryTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/MapItem;getSavedData(Lnet/minecraft/world/item/ItemStack;"
                    + "Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;"))
    private @Nullable MapItemSavedData vanadium$readMapInBackground(ItemStack stack, Level level,
                                                                    Operation<MapItemSavedData> original) {
        if (!Vanadium.config().enabled || !(level instanceof ServerLevel serverLevel)) {
            return original.call(stack, level);
        }
        return MapFiles.getOrRead(stack.get(DataComponents.MAP_ID), serverLevel);
    }

    /**
     * A map reaches further than a short view distance. Vanilla loads the chunks beyond, and drops them again, every
     * tick.
     */
    @WrapOperation(method = "update", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(II)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private @Nullable LevelChunk vanadium$loadedChunk(Level level, int x, int z, Operation<LevelChunk> original) {
        return level instanceof ServerLevel serverLevel
                ? serverLevel.getChunkSource().getChunkNow(x, z) : original.call(level, x, z);
    }

    @WrapOperation(method = "update", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/LevelChunk;isEmpty()Z"))
    private boolean vanadium$leaveUnloaded(@Nullable LevelChunk chunk, Operation<Boolean> original) {
        return chunk == null || original.call(chunk);
    }
}
