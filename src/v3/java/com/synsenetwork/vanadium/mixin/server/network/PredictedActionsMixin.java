package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.action.PredictedActions;
import com.synsenetwork.vanadium.action.PredictedActionsAccess;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import com.synsenetwork.vanadium.session.ConnectionAccess;
import com.synsenetwork.vanadium.session.PacketOutput;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Has {@link PredictedActions} acknowledge the client's block actions. Vanilla acknowledges the highest number that it
 * has seen, which would also end the prediction of a break that is still open.
 *
 * <p>Vanilla's handlers first run on the event loop, only to queue the packet, so nothing is decided there.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class PredictedActionsMixin implements PredictedActionsAccess {
    /** Captured before the listener is installed so the event loop need never read the live player. */
    @Unique
    private MinecraftServer vanadium$server;

    @Shadow
    public int ackBlockChangesUpTo;

    @Shadow
    private @Nullable Vec3 awaitingPositionFromClient;

    @Shadow
    private int awaitingTeleport;

    /** Null if the connection has no output of ours. */
    @Unique
    private @Nullable PredictedActions vanadium$actions;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$start(MinecraftServer server, Connection connection, ServerPlayer player,
            CommonListenerCookie cookie, CallbackInfo ci) {
        this.vanadium$server = server;
        PacketOutput output = ((ConnectionAccess) connection).vanadium$output();
        if (output != null) {
            this.vanadium$actions = PredictedActions.of((ServerGamePacketListenerImpl) (Object) this, output,
                    ((ConnectionChannelAccessor) connection).vanadium$channel().eventLoop());
        }
    }

    @Override
    public @Nullable PredictedActions vanadium$actions() {
        return this.vanadium$actions;
    }

    /** Null on the event loop, too. */
    @Unique
    private @Nullable PredictedActions vanadium$hostActions() {
        return this.vanadium$server.isSameThread() ? this.vanadium$actions : null;
    }

    @Unique
    private boolean vanadium$isTeleporting() {
        return this.awaitingPositionFromClient != null;
    }

    @WrapMethod(method = "handlePlayerAction")
    private void vanadium$receivePlayerAction(ServerboundPlayerActionPacket packet, Operation<Void> original) {
        PredictedActions actions = this.vanadium$hostActions();
        if (actions == null || !actions.receive(packet, this.vanadium$isTeleporting())) {
            original.call(packet);
        }
    }

    @WrapMethod(method = "handleUseItemOn")
    private void vanadium$receiveUseItemOn(ServerboundUseItemOnPacket packet, Operation<Void> original) {
        PredictedActions actions = this.vanadium$hostActions();
        if (actions == null || !actions.receive(packet, this.vanadium$isTeleporting())) {
            original.call(packet);
        }
    }

    @WrapMethod(method = "handleUseItem")
    private void vanadium$receiveUseItem(ServerboundUseItemPacket packet, Operation<Void> original) {
        PredictedActions actions = this.vanadium$hostActions();
        if (actions == null || !actions.receive(packet, this.vanadium$isTeleporting())) {
            original.call(packet);
        }
    }

    /** Before vanilla turns an outdated confirmation away. */
    @Inject(method = "handleAcceptTeleportPacket", at = @At("HEAD"))
    private void vanadium$confirmTeleport(ServerboundAcceptTeleportationPacket packet, CallbackInfo ci) {
        PredictedActions actions = this.vanadium$hostActions();
        if (actions != null) {
            actions.confirmTeleport(packet.id());
        }
    }

    /** What else a player does to their hand, their items, their game mode or others comes after their open breaks. */
    @Inject(method = {"handleSetCarriedItem", "handleContainerClick", "handleContainerButtonClick",
            "handleContainerClose", "handlePlaceRecipe", "handleSetCreativeModeSlot", "handlePickItemFromBlock",
            "handlePickItemFromEntity", "handleBundleItemSelectedPacket", "handleAttack", "handleInteract",
            "handlePunch", "handleChangeGameMode"}, at = @At("HEAD"))
    private void vanadium$settleBefore(CallbackInfo ci) {
        PredictedActions actions = this.vanadium$hostActions();
        if (actions != null) {
            actions.settleAll();
        }
    }

    /** At the end, so that vanilla has checked the number. Its tick then finds nothing to acknowledge. */
    @Inject(method = "ackBlockChangesUpTo", at = @At("RETURN"))
    private void vanadium$takeAcknowledgement(int sequence, CallbackInfo ci) {
        PredictedActions actions = this.vanadium$actions;
        if (actions != null) {
            this.ackBlockChangesUpTo = -1;
            actions.noteHandled(sequence);
        }
    }

    /** Connections tick after the levels, and this is where vanilla acknowledges. */
    @Inject(method = "tick", at = @At("HEAD"))
    private void vanadium$acknowledge(CallbackInfo ci) {
        PredictedActions actions = this.vanadium$actions;
        if (actions != null) {
            actions.endTick(this.vanadium$isTeleporting());
        }
    }

    @Override
    public void vanadium$beforeRespawn(ClientboundRespawnPacket packet) {
        PredictedActions actions = this.vanadium$hostActions();
        if (actions != null) {
            actions.respawn(packet.commonPlayerSpawnInfo().dimension(), this.awaitingTeleport);
        }
    }

    /** On a disconnect, and when the connection goes back to its configuration. */
    @Inject(method = "removePlayerFromWorld", at = @At("HEAD"))
    private void vanadium$close(CallbackInfo ci) {
        PredictedActions actions = this.vanadium$actions;
        if (actions != null) {
            actions.close();
        }
    }
}
