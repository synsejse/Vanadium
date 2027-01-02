package com.synsenetwork.vanadium.integration.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.integration.InterruptedCopies;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A copy is too short for two threads to meet in it by chance, so {@code SharedWordsChecks} gets into the middle of one
 * here. Hands the data on as it is, and allocates nothing: other checks count the bytes of a copy.
 */
@Mixin(PalettedContainer.class)
public abstract class InterruptedCopyMixin<T> {
    /** Once the original is marked as shared, and before the copy has the data. */
    @ModifyExpressionValue(method = "<init>(Lnet/minecraft/world/level/chunk/PalettedContainer;)V", at = @At(
            value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;copy()"
                    + "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;"))
    private PalettedContainer.Data<T> vanadium$interruptCopy(PalettedContainer.Data<T> data,
            @Local(argsOnly = true) PalettedContainer<T> source) {
        InterruptedCopies.interrupt(source);
        return data;
    }
}
