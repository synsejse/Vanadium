package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.synsenetwork.vanadium.palette.UsedIds;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla unpacks each section that is saved into an array of 4096 ints, with a map as large as the section's entries
 * are wide. {@link UsedIds} packs small palettes without either. Everything stays inside vanilla's lock, and vanilla
 * still chooses the format, lists the palette and makes the result.
 */
@Mixin(PalettedContainer.class)
public abstract class PalettePackMixin {
    /** In place of the unpacked entries, which nothing reads if there are {@link UsedIds}. */
    @Unique
    private static final int[] VANADIUM$NOT_UNPACKED = new int[0];

    /** Vanilla asks this only to size the map. */
    @WrapOperation(method = "pack", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/BitStorage;getBits()I"))
    private int vanadium$findUsedIds(BitStorage storage, Operation<Integer> original,
            @Share("usedIds") LocalRef<UsedIds> usedIds) {
        UsedIds found = UsedIds.find(storage);
        usedIds.set(found);
        return found == null ? original.call(storage) : found.bits();
    }

    @WrapOperation(method = "pack", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/PalettedContainer;reencodeContents("
                    + "Lnet/minecraft/util/BitStorage;Lnet/minecraft/world/level/chunk/Palette;"
                    + "Lnet/minecraft/world/level/chunk/Palette;)[I"))
    private <V> int[] vanadium$renumber(BitStorage storage, Palette<V> palette, Palette<V> saved,
            Operation<int[]> original, @Share("usedIds") LocalRef<UsedIds> usedIds) {
        UsedIds found = usedIds.get();
        if (found == null) {
            return original.call(storage, palette, saved);
        }
        found.renumber(palette, saved);
        return VANADIUM$NOT_UNPACKED;
    }

    @WrapOperation(method = "pack", at = @At(value = "NEW", target = "(II[I)Lnet/minecraft/util/SimpleBitStorage;"))
    private SimpleBitStorage vanadium$packDirectly(int bits, int entryCount, int[] contents,
            Operation<SimpleBitStorage> original, @Share("usedIds") LocalRef<UsedIds> usedIds) {
        UsedIds found = usedIds.get();
        return found == null ? original.call(bits, entryCount, contents) : found.pack(bits, entryCount);
    }
}
