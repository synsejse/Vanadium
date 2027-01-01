package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import net.minecraft.world.entity.ai.behavior.ShowTradesToPlayer;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A concurrent list for the items a villager holds up to a player. */
@Mixin(ShowTradesToPlayer.class)
public abstract class ShowTradesToPlayerMixin {
    @Shadow
    @Final
    @Mutable
    private List<ItemStack> displayItems;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.displayItems = new CopyOnWriteArrayList<>();
    }
}
