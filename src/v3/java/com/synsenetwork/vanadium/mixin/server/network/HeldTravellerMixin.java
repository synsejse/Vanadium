package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.travel.PortalTravel;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A player's client moves the player and what they ride, and falls through an End portal. While {@link PortalTravel}
 * holds either there, the client's moves don't count.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class HeldTravellerMixin {
    @Shadow
    public ServerPlayer player;

    @WrapOperation(method = "tickPlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;doTick()V"))
    private void vanadium$holdPlayer(ServerPlayer player, Operation<Void> original) {
        PortalTravel travel = player.portalProcess == null ? null : PortalTravel.of(player.level());
        if (travel == null || !travel.holdPlayer(player)) {
            original.call(player);
        }
    }

    @WrapMethod(method = "handlePlayerPositionChange")
    private void vanadium$refuseMove(double x, double y, double z, float yRot, float xRot, boolean onGround,
                                     boolean horizontalCollision, Operation<Void> original) {
        PortalTravel travel = PortalTravel.of(this.player.level());
        if (travel == null || !travel.refuseMove(this.player, new Vec3(x, y, z), yRot, xRot)) {
            original.call(x, y, z, yRot, xRot, onGround, horizontalCollision);
        }
    }

    /** After vanilla has sent the packet on to the server thread and looked for invalid numbers. */
    @Inject(method = "handleMoveVehicle", cancellable = true, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;updateAwaitingTeleport()Z"))
    private void vanadium$refuseVehicleMove(ServerboundMoveVehiclePacket packet, CallbackInfo ci) {
        PortalTravel travel = PortalTravel.of(this.player.level());
        if (travel != null && travel.refuseVehicleMove(this.player, packet.movingTo().position())) {
            ci.cancel();
        }
    }
}
