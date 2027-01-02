package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.menu.LandingClick;
import com.synsenetwork.vanadium.menu.MenuPacketsAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla works a click out when its packet comes. Here a turn may do that first, and vanilla's handler runs once it
 * has. What the player does next with their items waits for it: open clicks end before.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class MenuPacketsMixin implements MenuPacketsAccess {
    @Shadow
    public ServerPlayer player;

    /** Captured before the listener is installed so the event loop need never read the live player. */
    @Unique
    private MinecraftServer vanadium$menuServer;

    /** Null outside a click or a selected offer that a turn has worked out. */
    @Unique
    private @Nullable LandingClick vanadium$landingClick;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$noteServer(MinecraftServer server, Connection connection, ServerPlayer player,
            CommonListenerCookie cookie, CallbackInfo ci) {
        this.vanadium$menuServer = server;
    }

    @Override
    public void vanadium$setLandingClick(@Nullable LandingClick click) {
        this.vanadium$landingClick = click;
    }

    /** On the event loop vanilla's handler only queues the packet. */
    @WrapMethod(method = "handleContainerClick")
    private void vanadium$openClick(ServerboundContainerClickPacket packet, Operation<Void> original) {
        WorldSimulation simulation =
                this.vanadium$menuServer.isSameThread() ? WorldSimulation.of(this.player.level()) : null;
        if (simulation == null || !simulation.menus().click(this.player, packet, () -> original.call(packet))) {
            original.call(packet);
        }
    }

    /** Behind vanilla's checks of the menu, and before it compares the slots with what the client has guessed. */
    @WrapOperation(method = "handleContainerClick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/inventory/AbstractContainerMenu;clicked("
                    + "IILnet/minecraft/world/inventory/ContainerInput;Lnet/minecraft/world/entity/player/Player;)V"))
    private void vanadium$installClick(AbstractContainerMenu menu, int slot, int button, ContainerInput input,
            Player player, Operation<Void> original) {
        LandingClick click = this.vanadium$landingClick;
        // What the click sets off must not find it again.
        this.vanadium$landingClick = null;
        if (click == null || !click.install()) {
            original.call(menu, slot, button, input, player);
        }
    }

    /** On the event loop vanilla's handler only queues the packet. */
    @WrapMethod(method = "handleSelectTrade")
    private void vanadium$openSelection(ServerboundSelectTradePacket packet, Operation<Void> original) {
        WorldSimulation simulation =
                this.vanadium$menuServer.isSameThread() ? WorldSimulation.of(this.player.level()) : null;
        if (simulation == null
                || !simulation.menus().selectOffer(this.player, packet, () -> original.call(packet))) {
            original.call(packet);
        }
    }

    /** Behind vanilla's checks of the menu, and once it has noted which offer is selected. */
    @WrapOperation(method = "handleSelectTrade", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/inventory/MerchantMenu;tryMoveItems(I)V"))
    private void vanadium$installSelection(MerchantMenu menu, int offer, Operation<Void> original) {
        LandingClick selection = this.vanadium$landingClick;
        // What the selection sets off must not find it again.
        this.vanadium$landingClick = null;
        if (selection == null || !selection.install()) {
            original.call(menu, offer);
        }
    }

    /** Behind the call that leaves the event loop, where these handlers only queue the packet. */
    @Inject(method = {"handleSetCarriedItem", "handleContainerButtonClick", "handlePlaceRecipe",
            "handleSetCreativeModeSlot", "handlePickItemFromBlock", "handlePickItemFromEntity",
            "handleBundleItemSelectedPacket", "handleAttack", "handleInteract", "handlePlayerAction",
            "handleUseItemOn", "handleUseItem", "handleChangeGameMode"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread("
                    + "Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;"
                    + "Lnet/minecraft/server/level/ServerLevel;)V", shift = At.Shift.AFTER))
    private void vanadium$settleClicks(CallbackInfo ci) {
        this.vanadium$settleMenuClicks();
    }

    /** A command can look at or change the player's items. Vanilla runs it on the server thread. */
    @Inject(method = {"performUnsignedChatCommand", "performSignedChatCommand"}, at = @At("HEAD"))
    private void vanadium$settleBeforeCommand(CallbackInfo ci) {
        this.vanadium$settleMenuClicks();
    }

    /** On a disconnect, before the player is saved, and when the connection goes back to its configuration. */
    @Inject(method = "removePlayerFromWorld", at = @At("HEAD"))
    private void vanadium$settleBeforeLeaving(CallbackInfo ci) {
        this.vanadium$settleMenuClicks();
    }

    @Unique
    private void vanadium$settleMenuClicks() {
        WorldSimulation simulation = WorldSimulation.of(this.player.level());
        if (simulation != null) {
            simulation.menus().settleAll(this.player);
        }
    }
}
