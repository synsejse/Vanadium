package com.synsenetwork.vanadium.network

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.chunk.ParallelChunkCache
import com.synsenetwork.vanadium.chunk.TravellerAccess
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket
import net.minecraft.network.protocol.game.ServerboundChatAckPacket
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket
import net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket
import net.minecraft.network.protocol.game.ServerboundChatPacket
import net.minecraft.network.protocol.game.ServerboundChatSessionUpdatePacket
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket
import net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket
import net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket
import net.minecraft.network.protocol.ping.ServerboundPingRequestPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.ServerGamePacketListenerImpl
import net.minecraft.world.entity.Entity

/**
 * What a player does while a chunk around them, one they move into, or the other side of the portal they went through is still
 * loading. Vanilla waits for that chunk as soon as it reads a block of it, and everyone waits with it. Here the player alone
 * waits: they do not tick, and what they send is kept in order until the chunks are there. Server thread only.
 */
class HeldInput(private val connection: ServerGamePacketListenerImpl) {
    private class Held(val packet: Packet<*>, val handle: Runnable)

    private val held = ArrayDeque<Held>()

    /** How many ticks [held] has been waiting, less the client ticks of it that were caught up on. */
    private var credit = 0

    /** Whether [packet] has to wait, for a chunk or behind one that does. */
    fun holds(packet: Packet<*>): Boolean = !isIndependent(packet) && (held.isNotEmpty() || lacksChunks(packet))

    /** Keeps [packet], which [handle] handles. */
    fun add(packet: Packet<*>, handle: Runnable) {
        if (held.size == LIMIT) {
            connection.disconnect(Component.translatable("disconnect.timeout"))
            return
        }
        if (held.isEmpty()) {
            credit = 0
            PlayerInput.waiting.add(this)
        }
        held.addLast(Held(packet, handle))
    }

    /** Once per tick. */
    fun tick() {
        if (held.isNotEmpty()) credit++
        val player = connection.player
        // After a teleport vanilla loads the new surroundings once the client has confirmed it, which waits here for them.
        if (lacksChunks(player)) player.level().chunkSource.move(player)
    }

    /** Whether something can be handled now. */
    fun canResume(): Boolean = !connection.isAcceptingMessages || !lacksChunks(held.first().packet)

    /**
     * Handles what waited, as far as the chunks are there now; returns whether that was everything. The player's moves are
     * measured per tick, so each client tick that was held starts a new one, up to as many as the player waited.
     */
    fun resume(): Boolean {
        while (held.isNotEmpty() && canResume()) {
            val next = held.removeFirst()
            next.handle.run()
            if (next.packet is ServerboundClientTickEndPacket && credit > 0) {
                credit--
                (connection as PlayerConnectionAccess).`vanadium$startMoving`()
            }
        }
        return held.isEmpty()
    }

    private fun lacksChunks(packet: Packet<*>): Boolean {
        val player = connection.player
        if (lacksChunks(player)) return true
        if (player.isSpectator) return false
        val vehicle = player.rootVehicle
        return when (packet) {
            is ServerboundMovePlayerPacket -> vehicle === player && isLoadingAt(player, packet.getX(player.x), packet.getZ(player.z))
            is ServerboundMoveVehiclePacket -> isLoadingAt(vehicle, packet.movingTo.position().x, packet.movingTo.position().z)
            else -> false
        }
    }

    companion object {
        /** A client sends two or three packets a tick, so this takes over a minute. */
        private const val LIMIT = 4096

        /** Whether [player] cannot tick yet. Spectators do, vanilla's way: nothing in their tick needs the chunk. Any thread. */
        @JvmStatic
        fun lacksChunks(player: ServerPlayer): Boolean {
            if (!Vanadium.config().enabled || player.isRemoved) return false
            val vehicle = player.rootVehicle
            if ((vehicle as TravellerAccess).`vanadium$isTravelling`()) return true
            if (player.isSpectator) return false
            return player.touchingUnloadedChunk() || vehicle !== player && vehicle.touchingUnloadedChunk()
        }

        private fun isLoadingAt(entity: Entity, x: Double, z: Double): Boolean {
            val chunks = entity.level().chunkSource as? ParallelChunkCache ?: return false
            return chunks.isLoading(entity.boundingBox.move(x - entity.x, 0.0, z - entity.z))
        }

        /**
         * What does not depend on where the player is: chat, and what keeps the connection going. And mods' packets, of which only
         * the mod knows whether they can wait.
         */
        private fun isIndependent(packet: Packet<*>): Boolean = when (packet) {
            is ServerboundChatPacket, is ServerboundChatCommandPacket, is ServerboundChatCommandSignedPacket, is ServerboundChatAckPacket,
            is ServerboundChatSessionUpdatePacket, is ServerboundCommandSuggestionPacket, is ServerboundChunkBatchReceivedPacket,
            is ServerboundClientInformationPacket, is ServerboundPlayerLoadedPacket, is ServerboundClientCommandPacket,
            is ServerboundConfigurationAcknowledgedPacket, is ServerboundResourcePackPacket, is ServerboundCustomPayloadPacket,
            is ServerboundCustomClickActionPacket, is ServerboundPingRequestPacket,
            -> true
            else -> false
        }
    }
}
