package com.synsenetwork.vanadium.mixin.world.inventory;

import net.minecraft.world.inventory.MerchantContainer;
import net.minecraft.world.item.trading.Merchant;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Who a merchant's menu trades with, and which offer the player has selected. Vanilla only asks for them itself. */
@Mixin(MerchantContainer.class)
public interface MerchantContainerAccessor {
    @Accessor("merchant")
    Merchant vanadium$merchant();

    /** The offer's index as the client has sent it. Vanilla takes 0 for any offer. */
    @Accessor("selectionHint")
    int vanadium$selectedOffer();
}
