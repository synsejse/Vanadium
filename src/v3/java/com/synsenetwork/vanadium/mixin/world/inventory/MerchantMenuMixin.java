package com.synsenetwork.vanadium.mixin.world.inventory;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.trade.ResultRoom;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.Merchant;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Vanilla takes the whole payment for a result that only fits into the inventory in part, and the rest of it is lost.
 * Here such a trade doesn't happen, whether a turn has worked the click out or not.
 */
@Mixin(MerchantMenu.class)
public abstract class MerchantMenuMixin {
    @Shadow
    @Final
    protected static int RESULT_SLOT;

    @Shadow
    @Final
    private Merchant trader;

    /** Vanilla calls it once per trade, and an empty stack ends the click. */
    @WrapMethod(method = "quickMoveStack")
    private ItemStack vanadium$tradeWholeResult(Player player, int slot, Operation<ItemStack> original) {
        MerchantMenu menu = (MerchantMenu) (Object) this;
        if (slot == RESULT_SLOT && player instanceof ServerPlayer buyer
                && this.trader instanceof AbstractVillager merchant && ResultRoom.fitsOnlyInPart(menu)) {
            ResultRoom.correctClient(menu, merchant, buyer);
            return ItemStack.EMPTY;
        }
        return original.call(player, slot);
    }
}
