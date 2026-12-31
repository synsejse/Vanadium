package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.network.HeldInput;
import com.synsenetwork.vanadium.network.PlayerConnectionAccess;
import com.synsenetwork.vanadium.network.PlayerInput;
import com.synsenetwork.vanadium.tick.TickAttempt;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.TeleportTransition;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Objects;

/**
 * A player's tick belongs to its entity's task in the entity wave ({@code ServerLevelMixin} calls it there). The
 * server's connection list, from which vanilla ticks every player in turn once all levels are done, then finds it done.
 * It still ticks the players that no wave has: those who are dead and removed from their level, or in a level that does
 * not tick in parallel. A player whose chunks are still loading does not tick at all ({@link HeldInput}).
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerImplMixin extends ServerCommonPacketListenerImpl
        implements PlayerConnectionAccess {
    /** The last tick in which the connection list came to this player. A mod's fake players are not on it. */
    @Unique
    private int vanadium$listed = -1;

    @Unique
    private boolean vanadium$ticked;

    /** What the tick in the wave returned: whether the player was kicked. */
    @Unique
    private boolean vanadium$kicked;

    /** What it threw. The connection list disconnects the player for it, as if thrown there. */
    @Unique
    private @Nullable RuntimeException vanadium$failure;

    /** Whether the player has asked to respawn and the place is still loading; they stay on the death screen. */
    @Unique
    private boolean vanadium$respawning;

    @Unique
    private HeldInput vanadium$heldInput;

    @Shadow
    public ServerPlayer player;

    @Shadow
    private int receivedMovePacketCount;

    @Shadow
    private int knownMovePacketCount;

    @Shadow
    private @Nullable Entity lastVehicle;

    @Shadow
    private double vehicleFirstGoodX;

    @Shadow
    private double vehicleFirstGoodY;

    @Shadow
    private double vehicleFirstGoodZ;

    private ServerGamePacketListenerImplMixin(MinecraftServer server, Connection connection,
                                              CommonListenerCookie cookie) {
        super(server, connection, cookie);
    }

    @Shadow
    private boolean tickPlayer() {
        throw new AssertionError();
    }

    @Shadow
    public abstract void resetPosition();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createHeldInput(MinecraftServer server, Connection connection, ServerPlayer player,
                                          CommonListenerCookie cookie, CallbackInfo ci) {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "a player needs a running server");
        this.vanadium$heldInput = new HeldInput((ServerGamePacketListenerImpl) (Object) this, vanadium.playerInput());
    }

    /**
     * In vanilla a new player ticks before their first packet is handled, and that tick notes where their moves start.
     * Here ({@link PlayerInput}) their client's answer to where it was placed can come first: measured from 0, 0, 0 it
     * would be too far a move, for which the client is placed again.
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$startWherePlaced(CallbackInfo ci) {
        this.resetPosition();
    }

    @Override
    public HeldInput vanadium$heldInput() {
        return this.vanadium$heldInput;
    }

    @Override
    public void vanadium$startMoving() {
        this.resetPosition();
        this.knownMovePacketCount = this.receivedMovePacketCount;
        if (this.lastVehicle == null) {
            return;
        }

        this.vehicleFirstGoodX = this.lastVehicle.getX();
        this.vehicleFirstGoodY = this.lastVehicle.getY();
        this.vehicleFirstGoodZ = this.lastVehicle.getZ();
    }

    @Override
    public void vanadium$tickInWave() {
        if (this.vanadium$ticked || this.vanadium$listed != this.server.getTickCount() - 1
                || !this.connection.isConnected() || this.vanadium$heldInput.lacksChunks()) {
            return;
        }

        try {
            this.vanadium$kicked = this.tickPlayer();
        } catch (RuntimeException e) {
            this.vanadium$failure = e;
        }
        this.vanadium$ticked = true;
    }

    /** An attempt of its own: what follows takes the player back to where their client has moved them. */
    @WrapOperation(method = "tickPlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;doTick()V"))
    private void vanadium$tickWithoutWaiting(ServerPlayer player, Operation<Void> original) {
        if (Vanadium.config().enabled) {
            TickAttempt.tick(original::call, player);
        } else {
            original.call(player);
        }
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;tickPlayer()Z"))
    private boolean vanadium$tickOnce(ServerGamePacketListenerImpl self, Operation<Boolean> original) {
        this.vanadium$listed = this.server.getTickCount();
        this.vanadium$heldInput.tick();
        if (!this.vanadium$ticked) {
            return !this.vanadium$heldInput.lacksChunks() && original.call(self);
        }

        this.vanadium$ticked = false;
        RuntimeException failure = this.vanadium$failure;
        if (failure == null) {
            return this.vanadium$kicked;
        }

        this.vanadium$failure = null;
        throw failure;
    }

    /** Vanilla looks for the place, a bed or a random spot, while the server waits for its chunks. */
    @WrapMethod(method = "handleClientCommand")
    private void vanadium$respawnOnceLoaded(ServerboundClientCommandPacket packet, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        ServerPlayer dead = this.player;
        boolean respawns = packet.getAction() == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN
                && (dead.wonGame || dead.getHealth() <= 0);
        if (vanadium == null || !respawns || !this.server.isSameThread()) {
            original.call(packet);
            return;
        }
        if (this.vanadium$respawning) {
            return;
        }

        this.vanadium$respawning = true;
        vanadium.arrivals().search(
                () -> dead.findRespawnPositionAndUseSpawnBlock(false, TeleportTransition.DO_NOTHING), _ -> {
            this.vanadium$respawning = false;
            if (this.player == dead && this.connection.isConnected()) {
                original.call(packet);
            }
        }, failure -> {
            this.vanadium$respawning = false;
            this.onPacketError(packet, failure);
        });
    }
}
