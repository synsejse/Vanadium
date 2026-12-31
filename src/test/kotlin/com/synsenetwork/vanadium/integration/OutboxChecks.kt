package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.network.ConnectionAccess
import com.synsenetwork.vanadium.network.FrameEncoder
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelInitializer
import io.netty.channel.embedded.EmbeddedChannel
import java.io.ByteArrayOutputStream
import java.util.UUID
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.network.Connection
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket
import net.minecraft.network.protocol.common.custom.BrandPayload
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBundlePacket
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket
import net.minecraft.network.protocol.game.GameProtocols
import net.minecraft.network.protocol.game.VecDelta
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.UpdateInterval
import net.minecraft.world.entity.animal.pig.Pig

/** With and without batching, a connection puts the same bytes on the wire. */
internal class OutboxChecks private constructor(private val level: ServerLevel) {
    private val small = ClientboundMoveEntityPacket.Pos(7, VecDelta.Linear(5, -3, 900), true)
    private val large = ClientboundLevelChunkWithLightPacket(level.getChunk(0, 0), level.lightEngine, null, null)
    private val bundle = spawnBundle()

    private fun spawnBundle(): ClientboundBundlePacket {
        val pig = Pig(EntityTypes.PIG, level).apply { setPos(3.0, 70.0, -5.0) }
        val viewer = ServerPlayer(level.server, level, GameProfile(UUID.randomUUID(), "OutboxViewer"), ClientInformation.createDefault())
        val packets = ArrayList<Packet<in ClientGamePacketListener>>()
        val tracker = with(level.chunkSource.chunkMap) { TrackedEntity(pig, 64, UpdateInterval.periodic(3), true) }
        tracker.serverEntity.sendPairingData(viewer, packets::add)
        return ClientboundBundlePacket(packets)
    }

    private fun wire(threshold: Int, batch: Boolean): ByteArray {
        Vanadium.config().batchPackets = batch
        val protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(level.registryAccess()))
        val connection = Connection(PacketFlow.SERVERBOUND)
        val channel = EmbeddedChannel(object : ChannelInitializer<Channel>() {
            override fun initChannel(channel: Channel) {
                Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null)
                connection.configurePacketHandler(channel.pipeline())
            }
        })
        connection.setupCompression(threshold, true)
        connection.setupOutboundProtocol(protocol)
        val outbox = checkNotNull((connection as ConnectionAccess).`vanadium$outbox`()) { "a play connection without an outbox" }
        var delivered = 0

        fun send(packet: Packet<*>, flush: Boolean = false) = connection.send(packet, null, flush)
        send(small)
        send(large)
        send(bundle)
        connection.flushChannel()
        // The same packet again and again, as in a broadcast.
        for (packet in listOf(small, large, bundle)) repeat(3) { send(packet) }
        send(ClientboundCustomPayloadPacket(BrandPayload("vanadium")))
        connection.send(ClientboundKeepAlivePacket(7), { delivered++ }, false)
        send(small, true)
        // Frames made elsewhere, for this threshold and for others.
        for (made in listOf(threshold, 128, -1)) {
            val frames = Unpooled.buffer()
            for (packet in listOf(small, large, bundle)) {
                check(FrameEncoder.get().encode(packet, protocol, made, frames)) { "could not encode $packet" }
            }
            outbox.sendFrames(frames, made)
            send(small)
        }
        connection.flushChannel()
        check(delivered == 1) { "the listener ran $delivered times" }
        send(small)
        send(ClientboundStartConfigurationPacket.INSTANCE, true)
        check(channel.pipeline().get("outbound_config") != null) { "the terminal packet did not end the protocol" }
        val bytes = written(channel)
        channel.finishAndReleaseAll()
        return bytes
    }

    /** A mod's codec may write something else for each receiver: such a packet is not encoded once for all of them. */
    private fun checkAdaptedPackets() {
        val protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(level.registryAccess()))
        val adapting = object : ProtocolInfo<ClientGamePacketListener> by protocol {
            override fun codec(): StreamCodec<ByteBuf, Packet<in ClientGamePacketListener>> = StreamCodec.of({ buffer, packet ->
                PacketContext.orElseThrow().get(PacketContext.CONNECTION)
                protocol.codec().encode(buffer, packet)
            }, protocol.codec()::decode)
        }
        val encoder = FrameEncoder.get()
        val frames = Unpooled.buffer()
        val encoded = encoder.forEverybody { listOf(protocol, adapting, protocol).map { encoder.encode(small, it, 256, frames) } }
        check(encoded == listOf(true, false, true)) { "encoded for everybody: $encoded" }
        val twice = Unpooled.buffer()
        repeat(2) { encoder.encode(small, protocol, 256, twice) }
        check(frames == twice) { "a packet for one receiver was left among those for everybody" }
    }

    private fun written(channel: EmbeddedChannel): ByteArray {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val buffer = channel.readOutbound<ByteBuf>() ?: return bytes.toByteArray()
            buffer.readBytes(bytes, buffer.readableBytes())
            buffer.release()
        }
    }

    companion object {
        fun run(level: ServerLevel) {
            val checks = OutboxChecks(level)
            checks.checkAdaptedPackets()
            val previous = Vanadium.config().batchPackets
            try {
                for (threshold in listOf(-1, 64, 256)) {
                    val expected = checks.wire(threshold, false)
                    val batched = checks.wire(threshold, true)
                    check(batched.contentEquals(expected)) {
                        "threshold $threshold: ${batched.size} batched bytes differ from ${expected.size} at ${batched.indices.firstOrNull {
                            it >= expected.size || batched[it] != expected[it]
                        }}"
                    }
                    println("OUTBOX_PARITY_PASSED threshold=$threshold bytes=${expected.size}")
                }
            } finally {
                Vanadium.config().batchPackets = previous
            }
        }
    }
}
