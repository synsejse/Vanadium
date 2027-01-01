package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.travel.PlayerRespawn;
import com.synsenetwork.vanadium.travel.RespawnAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla loads the place of a respawn while it handles the packet that asks for one. {@link PlayerRespawn} prepares
 * it first, and then has vanilla handle the packet.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class PlayerRespawnMixin implements RespawnAccess {
    /** Captured before the listener is installed so the event loop need never read the live player. */
    @Unique
    private MinecraftServer vanadium$respawnServer;

    @Unique
    private PlayerRespawn vanadium$respawn;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$startRespawns(MinecraftServer server, Connection connection, ServerPlayer player,
            CommonListenerCookie cookie, CallbackInfo ci) {
        this.vanadium$respawnServer = server;
        this.vanadium$respawn = new PlayerRespawn(server, (ServerGamePacketListenerImpl) (Object) this);
    }

    @Override
    public PlayerRespawn vanadium$respawn() {
        return this.vanadium$respawn;
    }

    /** On the event loop vanilla's handler only queues the packet. */
    @WrapMethod(method = "handleClientCommand")
    private void vanadium$prepareRespawn(ServerboundClientCommandPacket packet, Operation<Void> original) {
        if (packet.getAction() == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN
                && this.vanadium$respawnServer.isSameThread()) {
            this.vanadium$respawn.ask(() -> original.call(packet));
        } else {
            original.call(packet);
        }
    }

    /** Before the player's tick, as if the packet had come just now. */
    @Inject(method = "tick", at = @At("HEAD"))
    private void vanadium$advanceRespawn(CallbackInfo ci) {
        this.vanadium$respawn.advance();
    }

    /** On a disconnect, and when the connection goes back to its configuration. */
    @Inject(method = "removePlayerFromWorld", at = @At("HEAD"))
    private void vanadium$endRespawns(CallbackInfo ci) {
        this.vanadium$respawn.close();
    }
}
