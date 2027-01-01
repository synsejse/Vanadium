package com.synsenetwork.vanadium.network;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.chunk.TravellerAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
import net.minecraft.network.protocol.game.ServerboundChatAckPacket;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket;
import net.minecraft.network.protocol.game.ServerboundChatPacket;
import net.minecraft.network.protocol.game.ServerboundChatSessionUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket;
import net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.ping.ServerboundPingRequestPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;

/**
 * What a player does while a chunk around them, one they move into, or the other side of the portal they went through
 * is still loading. Vanilla waits for that chunk as soon as it reads a block of it, and everyone waits with it. Here
 * the player alone waits: they do not tick, and what they send is kept in order until the chunks are there. Server
 * thread only, except for {@link #lacksChunks()}.
 */
public final class HeldInput {
    /** A client sends two or three packets a tick, so this takes over a minute. */
    private static final int LIMIT = 4096;

    /** A packet that waits, and what handles it. */
    private record Held(Packet<?> packet, Runnable handle) {
    }

    private final ServerGamePacketListenerImpl connection;
    private final PlayerInput input;
    private final ArrayDeque<Held> held = new ArrayDeque<>();

    /** How many ticks {@link #held} has been waiting, less the client ticks of it that were caught up on. */
    private int credit;

    /** @param input resumes this once the chunks are there */
    public HeldInput(ServerGamePacketListenerImpl connection, PlayerInput input) {
        this.connection = connection;
        this.input = input;
    }

    /**
     * Whether the player cannot tick yet. Spectators do, vanilla's way: nothing in their tick needs the chunk. Any
     * thread.
     */
    public boolean lacksChunks() {
        ServerPlayer player = this.connection.player;
        if (!Vanadium.config().enabled || player.isRemoved()) {
            return false;
        }

        Entity vehicle = player.getRootVehicle();
        if (((TravellerAccess) vehicle).vanadium$isTravelling()) {
            return true;
        }
        if (player.isSpectator()) {
            return false;
        }
        return player.touchingUnloadedChunk() || vehicle != player && vehicle.touchingUnloadedChunk();
    }

    /** Whether {@code packet} has to wait, for a chunk or behind one that does. */
    public boolean holds(Packet<?> packet) {
        return !isIndependent(packet) && (!this.held.isEmpty() || this.lacksChunks(packet));
    }

    /** Keeps {@code packet}, which {@code handle} handles. */
    public void add(Packet<?> packet, Runnable handle) {
        if (this.held.size() == LIMIT) {
            this.connection.disconnect(Component.translatable("disconnect.timeout"));
            return;
        }

        if (this.held.isEmpty()) {
            this.credit = 0;
            this.input.resumeLater(this);
        }
        this.held.addLast(new Held(packet, handle));
    }

    /** Once per tick. */
    public void tick() {
        if (!this.held.isEmpty()) {
            this.credit++;
        }

        // After a teleport vanilla loads the new surroundings once the client has confirmed it, which waits here for
        // them.
        if (this.lacksChunks()) {
            ServerPlayer player = this.connection.player;
            player.level().getChunkSource().move(player);
        }
    }

    /** Whether the first of what waits can be handled now. */
    boolean canResume() {
        return !this.connection.isAcceptingMessages() || !this.lacksChunks(this.held.getFirst().packet);
    }

    /**
     * Handles what waited, as far as the chunks are there now; returns whether that was everything. The player's moves
     * are measured per tick, so each client tick that was held starts a new one, up to as many as the player waited.
     */
    boolean resume() {
        while (!this.held.isEmpty() && this.canResume()) {
            Held next = this.held.removeFirst();
            next.handle.run();
            if (next.packet instanceof ServerboundClientTickEndPacket && this.credit > 0) {
                this.credit--;
                ((PlayerConnectionAccess) this.connection).vanadium$startMoving();
            }
        }
        return this.held.isEmpty();
    }

    private boolean lacksChunks(Packet<?> packet) {
        if (this.lacksChunks()) {
            return true;
        }

        ServerPlayer player = this.connection.player;
        if (player.isSpectator()) {
            return false;
        }

        Entity vehicle = player.getRootVehicle();
        return switch (packet) {
            case ServerboundMovePlayerPacket move ->
                    vehicle == player && isLoadingAt(player, move.getX(player.getX()), move.getZ(player.getZ()));
            case ServerboundMoveVehiclePacket move -> {
                Vec3 target = move.movingTo().position();
                yield isLoadingAt(vehicle, target.x, target.z);
            }
            default -> false;
        };
    }

    private static boolean isLoadingAt(Entity entity, double x, double z) {
        return entity.level().getChunkSource() instanceof ParallelChunkCache chunks
                && chunks.isLoading(entity.getBoundingBox().move(x - entity.getX(), 0.0, z - entity.getZ()));
    }

    /**
     * What does not depend on where the player is: chat, and what keeps the connection going. And mods' packets, of
     * which only the mod knows whether they can wait.
     */
    private static boolean isIndependent(Packet<?> packet) {
        return switch (packet) {
            case ServerboundChatPacket _, ServerboundChatCommandPacket _, ServerboundChatCommandSignedPacket _,
                 ServerboundChatAckPacket _, ServerboundChatSessionUpdatePacket _, ServerboundCommandSuggestionPacket _,
                 ServerboundChunkBatchReceivedPacket _, ServerboundClientInformationPacket _,
                 ServerboundPlayerLoadedPacket _, ServerboundClientCommandPacket _,
                 ServerboundConfigurationAcknowledgedPacket _, ServerboundResourcePackPacket _,
                 ServerboundCustomPayloadPacket _, ServerboundCustomClickActionPacket _,
                 ServerboundPingRequestPacket _ -> true;
            default -> false;
        };
    }
}
