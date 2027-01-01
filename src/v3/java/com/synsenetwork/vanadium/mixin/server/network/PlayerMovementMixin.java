package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.action.PredictedActions;
import com.synsenetwork.vanadium.action.PredictedActionsAccess;
import com.synsenetwork.vanadium.player.PlayerMovement;
import com.synsenetwork.vanadium.player.PlayerMovementAccess;
import com.synsenetwork.vanadium.player.ReadyMoves;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Hands each move to the player's turns as it arrives, and asks for their answer when vanilla handles it, which can be
 * before the next tick. Vanilla keeps its order of packets and its checks, and only skips the search for blocks.
 *
 * <p>Vanilla measures how far a player has gone in a tick from where that tick of the connection found them. It sets
 * that place only in the tick, so a teleport that is confirmed before the next one looks like a move of the player.
 * Each correction is confirmed just as early, and refused again. Here the place is known from the login on, and goes
 * along with a teleport. What the player has already gone in the tick still counts.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class PlayerMovementMixin implements PlayerMovementAccess {
    @Shadow
    public ServerPlayer player;

    /** Where vanilla measures a tick's moves from. */
    @Shadow
    private double firstGoodX;

    @Shadow
    private double firstGoodY;

    @Shadow
    private double firstGoodZ;

    /** Set once, by the server thread. The event loop and tests read it. */
    @Unique
    private volatile @Nullable PlayerMovement vanadium$movement;

    @Override
    public @Nullable PlayerMovement vanadium$movement() {
        return this.vanadium$movement;
    }

    @Shadow
    public abstract void resetPosition();

    /** The player is where they log in by then, and can confirm that before the connection's first tick. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$startAtLogin(CallbackInfo ci) {
        this.resetPosition();
    }

    /** Keeps the distance between the two places as it is, so that no teleport gives a player more of it. */
    @WrapOperation(method = "teleport(Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;teleportSetPosition("
                    + "Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V"))
    private void vanadium$carryStart(ServerPlayer player, PositionMoveRotation destination, Set<Relative> relatives,
            Operation<Void> original) {
        Vec3 gone = player.position().subtract(this.firstGoodX, this.firstGoodY, this.firstGoodZ);
        original.call(player, destination, relatives);

        // In this order it is exactly the destination if the player hasn't gone anywhere.
        Vec3 start = player.position().subtract(gone);
        this.firstGoodX = start.x;
        this.firstGoodY = start.y;
        this.firstGoodZ = start.z;
    }

    /**
     * A correction only takes back a move. If the start went along, a player could walk into a wall to get further the
     * other way.
     */
    @WrapOperation(method = "handlePlayerPositionChange", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;teleport(DDDFF)V"))
    private void vanadium$keepStart(ServerGamePacketListenerImpl listener, double x, double y, double z, float yRot,
            float xRot, Operation<Void> original) {
        double startX = this.firstGoodX;
        double startY = this.firstGoodY;
        double startZ = this.firstGoodZ;
        original.call(listener, x, y, z, yRot, xRot);

        this.firstGoodX = startX;
        this.firstGoodY = startY;
        this.firstGoodZ = startZ;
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
            try {
                original.call(packet);
            } finally {
                movement.submit(packet);
            }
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
            PredictedActions actions = ((PredictedActionsAccess) this).vanadium$actions();
            movement = PlayerMovement.open(this.player,
                    actions == null ? ReadyMoves.UNUSED : actions.readyMoves());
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
