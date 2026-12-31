package com.synsenetwork.vanadium.live

import io.netty.bootstrap.Bootstrap
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOption
import io.netty.channel.EventLoopGroup
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.handler.codec.ByteToMessageDecoder
import java.net.InetSocketAddress
import java.util.SplittableRandom
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.UUIDUtil
import net.minecraft.network.PacketListener
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.VarInt
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketType
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket
import net.minecraft.network.protocol.common.ClientboundPingPacket
import net.minecraft.network.protocol.common.CommonPacketTypes
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket
import net.minecraft.network.protocol.common.ServerboundPongPacket
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket
import net.minecraft.network.protocol.configuration.ClientboundSelectKnownPacks
import net.minecraft.network.protocol.configuration.ConfigurationPacketTypes
import net.minecraft.network.protocol.configuration.ConfigurationProtocols
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket
import net.minecraft.network.protocol.configuration.ServerboundSelectKnownPacks
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket
import net.minecraft.network.protocol.game.ClientboundRespawnPacket
import net.minecraft.network.protocol.game.GamePacketTypes
import net.minecraft.network.protocol.game.GameProtocols
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket
import net.minecraft.network.protocol.game.ServerboundAttackPacket
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket
import net.minecraft.network.protocol.game.ServerboundPunchPacket
import net.minecraft.network.protocol.handshake.ClientIntent
import net.minecraft.network.protocol.handshake.ClientIntentionPacket
import net.minecraft.network.protocol.handshake.HandshakeProtocols
import net.minecraft.network.protocol.login.ClientboundLoginCompressionPacket
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket
import net.minecraft.network.protocol.login.LoginPacketTypes
import net.minecraft.network.protocol.login.LoginProtocols
import net.minecraft.network.protocol.login.ServerboundHelloPacket
import net.minecraft.network.protocol.login.ServerboundLoginAcknowledgedPacket
import net.minecraft.server.level.ClientInformation
import net.minecraft.world.entity.PositionMoveRotation
import net.minecraft.world.phys.Vec3

/** The packets of one protocol phase a client must answer; everything else is skimmed (frame length and packet ID). */
private class Answered(details: ProtocolInfo.Details, types: Set<PacketType<*>>) {
    private val ids = HashSet<Int>()

    init {
        details.listPackets { type, id -> if (type in types) ids.add(id) }
        check(ids.size == types.size) { "the protocol lacks some of $types" }
    }

    operator fun contains(id: Int) = id in ids
}

/**
 * One simulated player on a real TCP connection: it logs in, finishes configuration and plays over the real protocol
 * on its own 20 Hz clock, like a real client. It walks between random points of the crowd area (jumping now and then),
 * hits the mob the fixture points it at, and probes the server with a started-and-aborted block break each second: the
 * time until its acknowledgement is what a player feels when touching a block.
 *
 * It decodes only the packets a client must answer, so the clients cost far less than the server they measure.
 * All state belongs to the connection's event loop, except [target] and [travels].
 */
internal class BotClient(private val index: Int, private val protocol: ClientProtocol, private val traffic: BotTraffic, private val radius: Double,
                         private val address: InetSocketAddress) : ByteToMessageDecoder() {
    val name = "Bot$index"
    private val random = SplittableRandom(index * 7919L + 17)
    private val inflater = Inflater()
    private val head = ByteArray(5)
    private var inbound: ProtocolInfo<*> = LoginProtocols.CLIENTBOUND
    private var outbound: ProtocolInfo<*> = HandshakeProtocols.SERVERBOUND
    private var answered = LOGIN
    private var compressed = false
    private var lastRead = 0L

    private var position = PositionMoveRotation(Vec3.ZERO, Vec3.ZERO, 0f, 0f)
    private var placed = false
    private var loaded = false
    private var tick = 0
    private var goalX = 0.0
    private var goalZ = 0.0
    private var ground = 0.0
    private var jump = -1
    private var sequence = 0
    private var probeSent = 0L
    private var probed: BlockPos? = null

    /** Network ID of the mob to hit next, set by the fixture on the server thread; 0: none. */
    @Volatile var target = 0

    /** Set by the fixture once the bot goes where nobody has been: what it feels then says nothing about the crowd. */
    @Volatile var travels = false

    /** Why the connection ended, if it did. */
    @Volatile var failure: String? = null
        private set

    private lateinit var connection: ChannelFuture

    fun connect(group: EventLoopGroup) {
        connection = Bootstrap().group(group).channel(NioSocketChannel::class.java).option(ChannelOption.TCP_NODELAY, true).handler(this)
            .connect(address)
        connection.addListener { if (!it.isSuccess) failure = "could not connect: ${it.cause()}" }
    }

    fun disconnect() {
        connection.channel().close()
    }

    @Suppress("DEPRECATION") // Vanilla marks the packet's constructor as its own; there is no other way to say hello.
    override fun channelActive(ctx: ChannelHandlerContext) {
        send(ctx, ClientIntentionPacket(SharedConstants.getCurrentVersion().protocolVersion(), address.hostString, address.port, ClientIntent.LOGIN))
        outbound = LoginProtocols.SERVERBOUND
        send(ctx, ServerboundHelloPacket(name, UUIDUtil.createOfflinePlayerUUID(name)))
        ctx.flush()
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        if (failure == null) failure = "connection closed"
        super.channelInactive(ctx)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        failure = "client error: $cause"
        cause.printStackTrace()
        ctx.close()
    }

    override fun handlerRemoved0(ctx: ChannelHandlerContext) = inflater.end()

    override fun decode(ctx: ChannelHandlerContext, input: ByteBuf, out: MutableList<Any>) {
        val now = System.nanoTime()
        if (loaded && lastRead != 0L) delays().gap(now - lastRead)
        lastRead = now
        val start = input.readerIndex()
        while (input.isReadable) {
            val mark = input.readerIndex()
            val length = frameLength(input)
            if (length < 0 || input.readableBytes() < length) {
                input.readerIndex(mark)
                break
            }
            val end = input.readerIndex() + length
            traffic.packets.increment()
            frame(ctx, input.slice(input.readerIndex(), length))
            input.readerIndex(end)
        }
        traffic.bytes.add((input.readerIndex() - start).toLong())
        ctx.flush()
    }

    /** The frame's three-byte-at-most length, or -1 while it is incomplete. */
    private fun frameLength(input: ByteBuf): Int {
        var length = 0
        for (i in 0 until 3) {
            if (!input.isReadable) return -1
            val byte = input.readByte().toInt()
            length = length or (byte and 127 shl i * 7)
            if (byte and 128 == 0) return length
        }
        error("frame length wider than 21 bits")
    }

    private fun frame(ctx: ChannelHandlerContext, frame: ByteBuf) {
        val size = if (compressed) VarInt.read(frame) else 0
        if (size == 0) {
            val body = frame.readerIndex()
            val id = VarInt.read(frame)
            if (loaded) traffic.census.add(id, frame.writerIndex() - body)
            if (id in answered) handle(ctx, frame.readerIndex(body))
            return
        }
        try {
            // Inflate just the packet ID: nearly every compressed packet is a chunk the bot has no use for.
            inflater.setInput(frame.nioBuffer())
            val count = inflater.inflate(head)
            val id = VarInt.read(Unpooled.wrappedBuffer(head, 0, count))
            if (loaded) traffic.census.add(id, frame.writerIndex() - frame.readerIndex())
            if (id !in answered) return
            val body = head.copyOf(size)
            var length = count
            while (length < size) length += inflater.inflate(body, length, size - length)
            handle(ctx, Unpooled.wrappedBuffer(body))
        } finally {
            inflater.reset()
        }
    }

    private fun handle(ctx: ChannelHandlerContext, body: ByteBuf) {
        when (val packet = inbound.codec().decode(body)) {
            is ClientboundLoginCompressionPacket -> compressed = true
            is ClientboundLoginFinishedPacket -> {
                send(ctx, ServerboundLoginAcknowledgedPacket.INSTANCE)
                inbound = ConfigurationProtocols.CLIENTBOUND
                outbound = ConfigurationProtocols.SERVERBOUND
                answered = CONFIGURATION
                val defaults = ClientInformation.createDefault()
                send(ctx, ServerboundClientInformationPacket(ClientInformation(defaults.language, 32, defaults.chatVisibility, defaults.chatColors,
                    defaults.modelCustomisation, defaults.mainHand, defaults.textFilteringEnabled, defaults.allowsListing, defaults.particleStatus)))
            }
            is ClientboundSelectKnownPacks -> send(ctx, ServerboundSelectKnownPacks(packet.knownPacks()))
            is ClientboundFinishConfigurationPacket -> {
                send(ctx, ServerboundFinishConfigurationPacket.INSTANCE)
                inbound = protocol.clientbound
                outbound = protocol.serverbound
                answered = GAME
                // Like real clients', the clocks of the bots have no common phase.
                ctx.executor().scheduleAtFixedRate({ tick(ctx) }, random.nextLong(TICK_NANOS), TICK_NANOS, TimeUnit.NANOSECONDS)
            }
            is ClientboundKeepAlivePacket -> send(ctx, ServerboundKeepAlivePacket(packet.id))
            is ClientboundPingPacket -> send(ctx, ServerboundPongPacket(packet.id))
            is ClientboundPlayerPositionPacket -> {
                position = PositionMoveRotation.calculateAbsolute(position, packet.change(), packet.relatives())
                val at = position.position()
                send(ctx, ServerboundAcceptTeleportationPacket(packet.id(), at.x, at.y, at.z, position.yRot(), position.xRot()))
                if (placed) traffic.corrections.increment()
                placed = true
                ground = at.y
                jump = -1
                chooseGoal()
            }
            is ClientboundChunkBatchFinishedPacket -> {
                send(ctx, ServerboundChunkBatchReceivedPacket(CHUNKS_PER_TICK))
                if (!loaded && placed) {
                    loaded = true
                    send(ctx, ServerboundPlayerLoadedPacket())
                }
            }
            is ClientboundPlayerCombatKillPacket -> send(ctx, ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))
            is ClientboundRespawnPacket -> {
                // Another dimension or another life: it plays on once it has its first chunks there.
                placed = false
                loaded = false
                probed = null
                probeSent = 0L
            }
            is ClientboundBlockChangedAckPacket -> if (probeSent != 0L && packet.sequence() >= sequence) {
                delays().acknowledged(System.nanoTime() - probeSent)
                probeSent = 0L
            }
            is ClientboundLoginDisconnectPacket -> failure = "refused: ${packet.reason()}"
            is ClientboundDisconnectPacket -> failure = "kicked: ${packet.reason().string}"
        }
    }

    private fun delays() = if (travels) traffic.travellers else traffic.crowd

    private fun chooseGoal() {
        goalX = random.nextDouble(-radius, radius)
        goalZ = random.nextDouble(-radius, radius)
    }

    /** One client tick: a step towards the goal, the fight and the block probe, closed by the tick-end packet. */
    private fun tick(ctx: ChannelHandlerContext) {
        if (!loaded || !ctx.channel().isActive) return
        tick++
        val from = position.position()
        var dx = goalX - from.x
        var dz = goalZ - from.z
        // Who travels stays where it arrives: the way back is long.
        val distance = if (travels) 0.0 else hypot(dx, dz)
        if (distance < WALK) {
            chooseGoal()
            dx = 0.0
            dz = 0.0
        } else {
            dx *= WALK / distance
            dz *= WALK / distance
        }
        if (jump < 0 && !travels && random.nextInt(60) == 0) jump = 0
        val height = if (jump >= 0) JUMP[jump] else 0.0
        val yaw = if (distance < WALK) position.yRot() else (atan2(dz, dx) * 180.0 / PI).toFloat() - 90f
        val to = Vec3(from.x + dx, ground + height, from.z + dz)
        position = PositionMoveRotation(to, Vec3.ZERO, yaw, 0f)
        send(ctx, ServerboundMovePlayerPacket.PosRot(to.x, to.y, to.z, yaw, 0f, jump < 0, false))
        if (jump >= 0 && ++jump == JUMP.size) jump = -1

        val hit = target
        if (hit != 0) {
            target = 0
            send(ctx, ServerboundAttackPacket(hit))
            send(ctx, ServerboundPunchPacket.INSTANCE)
        }
        probed?.let {
            send(ctx, ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, it, Direction.DOWN))
            probed = null
        }
        if ((tick + index) % 20 == 0 && probeSent == 0L) {
            val below = BlockPos(floor(to.x).toInt(), floor(ground).toInt() - 1, floor(to.z).toInt())
            probed = below
            probeSent = System.nanoTime()
            send(ctx, ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, below, Direction.UP, ++sequence))
        }
        send(ctx, ServerboundClientTickEndPacket.INSTANCE)
        ctx.flush()
    }

    private fun send(ctx: ChannelHandlerContext, packet: Packet<*>) {
        val body = ctx.alloc().buffer()
        try {
            encode(outbound, body, packet)
            val frame = ctx.alloc().buffer(body.readableBytes() + 4)
            VarInt.write(frame, body.readableBytes() + if (compressed) 1 else 0)
            // Zero uncompressed length: the body follows as it is.
            if (compressed) frame.writeByte(0)
            ctx.write(frame.writeBytes(body), ctx.voidPromise())
        } finally {
            body.release()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : PacketListener> encode(protocol: ProtocolInfo<T>, output: ByteBuf, packet: Packet<*>) =
        protocol.codec().encode(output, packet as Packet<in T>)

    private companion object {
        const val TICK_NANOS = 50_000_000L
        /** Vanilla walking speed in blocks per tick. */
        const val WALK = 0.2158
        const val CHUNKS_PER_TICK = 25f
        /** Heights above the ground during a vanilla jump, one per tick. */
        val JUMP = doubleArrayOf(0.42, 0.7532, 1.0013, 1.1661, 1.2492, 1.1767, 1.0244, 0.7967, 0.4952, 0.1212)

        val LOGIN = Answered(LoginProtocols.CLIENTBOUND_TEMPLATE.details(), setOf(LoginPacketTypes.CLIENTBOUND_LOGIN_COMPRESSION,
            LoginPacketTypes.CLIENTBOUND_LOGIN_FINISHED, LoginPacketTypes.CLIENTBOUND_LOGIN_DISCONNECT))
        val CONFIGURATION = Answered(ConfigurationProtocols.CLIENTBOUND_TEMPLATE.details(), setOf(ConfigurationPacketTypes.CLIENTBOUND_SELECT_KNOWN_PACKS,
            ConfigurationPacketTypes.CLIENTBOUND_FINISH_CONFIGURATION, CommonPacketTypes.CLIENTBOUND_PING, CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE,
            CommonPacketTypes.CLIENTBOUND_DISCONNECT))
        val GAME = Answered(GameProtocols.CLIENTBOUND_TEMPLATE.details(), setOf(CommonPacketTypes.CLIENTBOUND_PING, CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE,
            CommonPacketTypes.CLIENTBOUND_DISCONNECT, GamePacketTypes.CLIENTBOUND_PLAYER_POSITION, GamePacketTypes.CLIENTBOUND_CHUNK_BATCH_FINISHED,
            GamePacketTypes.CLIENTBOUND_BLOCK_CHANGED_ACK, GamePacketTypes.CLIENTBOUND_PLAYER_COMBAT_KILL, GamePacketTypes.CLIENTBOUND_RESPAWN))
    }
}
