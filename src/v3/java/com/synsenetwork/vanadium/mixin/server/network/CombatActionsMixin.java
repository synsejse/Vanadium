package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla hits at the click. Here a turn may work the blow out first, and what the player does next waits for it: an
 * open strike ends before its player changes their hand, their items or the target, and before its target or its player
 * disconnects.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class CombatActionsMixin {
    @Shadow
    public ServerPlayer player;

    /** Behind vanilla's checks of the click. */
    @WrapOperation(method = "handleAttack", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;attack(Lnet/minecraft/world/entity/Entity;)V"))
    private void vanadium$strike(ServerPlayer player, Entity target, Operation<Void> original) {
        WorldSimulation simulation = WorldSimulation.of(player.level());
        if (simulation == null || !simulation.combat().strike(player, target)) {
            original.call(player, target);
        }
    }

    /** Behind the call that leaves the event loop, where these handlers only queue the packet. */
    @Inject(method = {"handleSetCarriedItem", "handleContainerClick", "handleContainerButtonClick",
            "handleContainerClose", "handlePlaceRecipe", "handleSetCreativeModeSlot", "handlePickItemFromBlock",
            "handlePickItemFromEntity", "handleBundleItemSelectedPacket", "handleInteract", "handlePlayerAction",
            "handleUseItemOn", "handleUseItem", "handleChangeGameMode"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread("
                    + "Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;"
                    + "Lnet/minecraft/server/level/ServerLevel;)V", shift = At.Shift.AFTER))
    private void vanadium$settleStrikes(CallbackInfo ci) {
        WorldSimulation simulation = WorldSimulation.of(this.player.level());
        if (simulation != null) {
            simulation.combat().settleAll(this.player);
        }
    }

    /** Before vanilla saves the player and takes them out of the level. */
    @Inject(method = "onDisconnect", at = @At("HEAD"))
    private void vanadium$settleBeforeLeaving(CallbackInfo ci) {
        WorldSimulation simulation = WorldSimulation.of(this.player.level());
        if (simulation != null) {
            simulation.combat().settleBeforeLeaving(this.player);
        }
    }
}
