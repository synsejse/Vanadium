package com.synsenetwork.vanadium.live

import com.mojang.authlib.GameProfile
import io.netty.bootstrap.Bootstrap
import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.ByteBuf
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInitializer
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.local.LocalAddress
import io.netty.channel.local.LocalChannel
import io.netty.channel.local.LocalIoHandler
import io.netty.channel.local.LocalServerChannel
import java.util.Queue
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import net.minecraft.network.CompressionDecoder
import net.minecraft.network.CompressionEncoder
import net.minecraft.network.Connection
import net.minecraft.network.PacketEncoder
import net.minecraft.network.UnconfiguredPipelineHandler
import net.minecraft.network.VarInt
import net.minecraft.network.Varint21FrameDecoder
import net.minecraft.network.Varint21LengthFieldPrepender
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket
import net.minecraft.network.protocol.common.CommonPacketTypes
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket
import net.minecraft.network.protocol.game.ClientboundBundleDelimiterPacket
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket
import net.minecraft.network.protocol.game.GamePacketTypes
import net.minecraft.network.protocol.game.GameProtocols
import net.minecraft.network.protocol.game.ServerGamePacketListener
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.CommonListenerCookie
import net.minecraft.server.network.EventLoopGroupHolder
import net.minecraft.server.network.ServerGamePacketListenerImpl
import net.minecraft.world.entity.PositionMoveRotation
import net.minecraft.world.phys.Vec3

/**
 * A real player, joined through PlayerList, with a client at the other end of an in-process channel. Packets cross
 * vanilla's framing, compression and codecs in both directions, on the event loop of either end, so to the server it is
 * a remote player. The client answers what a real one has to, and ticks whenever the server ticks the connection.
 * This does not test login, encryption, TCP or a graphical client.
 *
 * With [recording] the client keeps what it receives, and a packet it sends has reached the server before [send]
 * returns. Without, it decodes only what it has to answer, and costs a benchmark's server thread next to nothing.
 * [create] may make a player that watches itself, until a respawn replaces it.
 */
internal class TestPlayer(level: ServerLevel, name: String, position: Vec3, private val recording: Boolean = true,
                          create: (MinecraftServer, ServerLevel, GameProfile, ClientInformation) -> ServerPlayer = ::ServerPlayer) : AutoCloseable {
    private val server = level.server
    private val protocol = ClientProtocol(server.registryAccess())
    private val received = ConcurrentLinkedQueue<Packet<*>>()
    private val placements = AtomicLong()
    @Volatile private var failure: Throwable? = null

    /** Where the client is; only its event loop uses this. */
    private var clientPosition = PositionMoveRotation(position, Vec3.ZERO, 0f, 0f)
    private val connection = ServerEnd()
    private val client: Channel = connect()

    /** The server's player; a respawn replaces it. */
    val player: ServerPlayer get() = (connection.packetListener as ServerGamePacketListenerImpl).player

    /** What the client received, a bundle as its parts. Waits for everything the server has flushed until now. */
    val packets: Queue<Packet<*>>
        get() {
            check(recording) { "this client keeps no packets" }
            settle()
            return received
        }

    /** How often the server placed the player: when it joined, then for every teleport and rejected move. */
    val placed: Long get() = placements.get()

    init {
        check(server.isSameThread) { "test players must join on the server thread" }
        val joining = create(server, level, GameProfile(UUID.randomUUID(), name), ClientInformation.createDefault())
        joining.setPos(position.x, position.y, position.z)
        connection.setupCompression(server.compressionThreshold, true)
        connection.setupOutboundProtocol(protocol.clientbound)
        server.playerList.placeNewPlayer(connection, joining, CommonListenerCookie.createInitial(joining.gameProfile, false))
        server.connection.connections.add(connection)
        send(ServerboundPlayerLoadedPacket())
    }

    /** The server handles it before its next tick, like any client's. */
    fun send(packet: Packet<in ServerGamePacketListener>) {
        check(connection.isConnected) { "test player is disconnected" }
        client.eventLoop().execute {
            if (packet is ServerboundMovePlayerPacket) {
                val from = clientPosition.position()
                clientPosition = PositionMoveRotation(Vec3(packet.getX(from.x), packet.getY(from.y), packet.getZ(from.z)), Vec3.ZERO,
                    packet.getYRot(clientPosition.yRot()), packet.getXRot(clientPosition.xRot()))
            }
            client.writeAndFlush(packet)
        }
        if (recording) settle()
    }

    override fun close() {
        check(server.isSameThread)
        connection.disconnect(Component.literal("test completed"))
        connection.handleDisconnection()
        server.connection.connections.remove(connection)
        client.close()
    }

    /** Returns once everything flushed before, at either end, has arrived at the other. */
    private fun settle() {
        // What one end answers has crossed after the second round.
        repeat(2) {
            connection.channel.eventLoop().submit {}.syncUninterruptibly()
            client.eventLoop().submit {}.syncUninterruptibly()
        }
        val failed = failure
        if (failed != null) throw IllegalStateException("the test client failed", failed)
    }

    private fun connect(): Channel {
        val address = LocalAddress(TestPlayer::class.java)
        val listening = ServerBootstrap().group(EventLoopGroupHolder.local().eventLoopGroup()).channel(LocalServerChannel::class.java)
            .childHandler(object : ChannelInitializer<Channel>() {
                override fun initChannel(channel: Channel) {
                    Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null)
                    // There is no login: the connection goes straight to the play protocol.
                    channel.pipeline().replace("decoder", "inbound_config", UnconfiguredPipelineHandler.Inbound())
                    connection.configurePacketHandler(channel.pipeline())
                }
            }).bind(address).syncUninterruptibly().channel()
        val threshold = server.compressionThreshold
        val channel = Bootstrap().group(CLIENT_LOOP).channel(LocalChannel::class.java).handler(object : ChannelInitializer<Channel>() {
            override fun initChannel(channel: Channel) {
                val pipeline = channel.pipeline()
                pipeline.addLast(Varint21FrameDecoder(null))
                if (threshold >= 0) pipeline.addLast(CompressionDecoder(threshold, true))
                pipeline.addLast(Varint21LengthFieldPrepender())
                if (threshold >= 0) pipeline.addLast(CompressionEncoder(threshold))
                pipeline.addLast(PacketEncoder(protocol.serverbound), ClientEnd())
            }
        }).connect(address).syncUninterruptibly().channel()
        connection.active.get(10, TimeUnit.SECONDS)
        listening.close()
        return channel
    }

    private inner class ServerEnd : Connection(PacketFlow.SERVERBOUND) {
        val active = CompletableFuture<Channel>()
        val channel: Channel get() = active.getNow(null)

        override fun channelActive(context: ChannelHandlerContext) {
            super.channelActive(context)
            active.complete(context.channel())
        }

        /** Only remote clients get chunks in batches they acknowledge. */
        override fun isMemoryConnection() = false

        override fun tick() {
            super.tick()
            if (isConnected) client.writeAndFlush(ServerboundClientTickEndPacket.INSTANCE)
        }
    }

    private inner class ClientEnd : SimpleChannelInboundHandler<ByteBuf>() {
        override fun channelRead0(context: ChannelHandlerContext, body: ByteBuf) {
            if (!recording && VarInt.read(body.duplicate()) !in ANSWERED) return
            val packet = protocol.clientbound.codec().decode(body)
            check(!body.isReadable) { "${body.readableBytes()} bytes left behind $packet" }
            if (recording && packet !is ClientboundBundleDelimiterPacket) received.add(packet)
            when (packet) {
                is ClientboundPlayerPositionPacket -> {
                    clientPosition = PositionMoveRotation.calculateAbsolute(clientPosition, packet.change(), packet.relatives())
                    val at = clientPosition.position()
                    context.channel().writeAndFlush(ServerboundAcceptTeleportationPacket(packet.id(), at.x, at.y, at.z,
                        clientPosition.yRot(), clientPosition.xRot()))
                    placements.incrementAndGet()
                }
                is ClientboundChunkBatchFinishedPacket -> context.channel().writeAndFlush(ServerboundChunkBatchReceivedPacket(64f))
                is ClientboundKeepAlivePacket -> context.channel().writeAndFlush(ServerboundKeepAlivePacket(packet.id))
            }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun exceptionCaught(context: ChannelHandlerContext, cause: Throwable) {
            if (failure == null) failure = cause
        }
    }

    private companion object {
        val CLIENT_LOOP = MultiThreadIoEventLoopGroup(1, Thread.ofPlatform().daemon().name(WindowCounters.CLIENT_THREADS, 0).factory(),
            LocalIoHandler.newFactory())

        /** Network IDs of the packets a client has to answer. */
        val ANSWERED = HashSet<Int>()

        init {
            val types = setOf(CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE, GamePacketTypes.CLIENTBOUND_PLAYER_POSITION,
                GamePacketTypes.CLIENTBOUND_CHUNK_BATCH_FINISHED)
            GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets { type, id -> if (type in types) ANSWERED.add(id) }
        }
    }
}
