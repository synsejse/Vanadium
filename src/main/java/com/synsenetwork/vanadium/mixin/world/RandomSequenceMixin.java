package com.synsenetwork.vanadium.mixin.world;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.concurrent.LockedRandomSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.RandomSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** One generator per loot table and world: two mobs of a kind that die in the same wave roll from the same one. */
@Mixin(RandomSequence.class)
public abstract class RandomSequenceMixin {
    @ModifyReturnValue(method = "random", at = @At("RETURN"))
    private RandomSource vanadium$drawOneAtATime(RandomSource source) {
        return new LockedRandomSource(source);
    }
}
