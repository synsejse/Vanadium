package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.player.PlayerMovement;
import com.synsenetwork.vanadium.player.PlayerMovementAccess;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hands each move to the player's turns as it arrives, and asks for their answer when vanilla handles it. Vanilla
 * keeps its order of packets and its checks, and only skips the search for blocks.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class PlayerMovementMixin implements PlayerMovementAccess {
    @Shadow
    public ServerPlayer player;

    /** Set once, by the server thread. The event loop and tests read it. */
    @Unique
    private volatile @Nullable PlayerMovement vanadium$movement;

    @Override
    public @Nullable PlayerMovement vanadium$movement() {
        return this.vanadium$movement;
    }

    /** Called twice per packet: on the event loop, where vanilla queues it and throws, and on the server thread. */
    @WrapMethod(method = "handleMovePlayer")
    private void vanadium$handleMove(ServerboundMovePlayerPacket packet, Operation<Void> original) {
        PlayerMovement movement = this.vanadium$movement;
        if (movement == null) {
            original.call(packet);
            return;
        }
        if (!movement.isServerThread()) {
            movement.receive(packet);
            original.call(packet);
            return;
        }

        movement.begin(this.player, packet);
        try {
            original.call(packet);
        } finally {
            movement.end(this.player);
        }
    }

    @WrapOperation(method = "handlePlayerPositionChange", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;isEntityCollidingWithAnythingNew("
                    + "Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/world/entity/Entity;"
                    + "Lnet/minecraft/world/phys/AABB;DDD)Z"))
    private boolean vanadium$collidesAtTarget(ServerGamePacketListenerImpl listener, LevelReader level, Entity entity,
            AABB oldBox, double x, double y, double z, Operation<Boolean> original) {
        PlayerMovement movement = this.vanadium$movement;
        if (movement != null && movement.isTargetFree(this.player, x, y, z)) {
            return false;
        }
        return original.call(listener, level, entity, oldBox, x, y, z);
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void vanadium$followTick(CallbackInfo ci) {
        PlayerMovement movement = this.vanadium$movement;
        if (movement == null) {
            movement = PlayerMovement.open(this.player);
            this.vanadium$movement = movement;
        }
        if (movement != null) {
            movement.tick(this.player);
        }
    }

    /** Both for a lost connection and for one that goes back to the configuration phase. */
    @Inject(method = "removePlayerFromWorld", at = @At("HEAD"))
    private void vanadium$endMovement(CallbackInfo ci) {
        PlayerMovement movement = this.vanadium$movement;
        if (movement != null) {
            movement.close();
        }
    }
}
