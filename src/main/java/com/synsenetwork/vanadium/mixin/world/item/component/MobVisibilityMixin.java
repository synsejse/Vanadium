package com.synsenetwork.vanadium.mixin.world.item.component;

import com.synsenetwork.vanadium.entity.PlayerPositions;
import net.minecraft.core.HolderSet;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.component.MobVisibility;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tells the search for the nearest player when an item extends the range at which mobs see its wearer. */
@Mixin(MobVisibility.class)
public abstract class MobVisibilityMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$noteLongerRange(HolderSet<EntityType<?>> targetingEntityTypes, float visibility,
                                          CallbackInfo ci) {
        if (visibility > 1) {
            PlayerPositions.rangesVary = true;
        }
    }
}
