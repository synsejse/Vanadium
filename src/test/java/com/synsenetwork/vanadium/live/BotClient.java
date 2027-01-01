package com.synsenetwork.vanadium.live;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ClientboundSelectKnownPacks;
import net.minecraft.network.protocol.configuration.ConfigurationPacketTypes;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ServerboundSelectKnownPacks;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.handshake.ClientIntent;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.network.protocol.handshake.HandshakeProtocols;
import net.minecraft.network.protocol.login.ClientboundLoginCompressionPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
import net.minecraft.network.protocol.login.LoginPacketTypes;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundLoginAcknowledgedPacket;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * One simulated player on a real TCP connection: it logs in, finishes configuration and plays over the real protocol
 * on its own 20 Hz clock, like a real client. It walks between random points of the crowd area, jumping now and then,
 * hits the mob that the fixture points it at, and probes the server with a started and aborted block break each second:
 * the time until its acknowledgement is what a player feels when touching a block.
 *
 * <p>It decodes only the packets that a client must answer and skims the others, their frame's length and their ID, so
 * the clients cost far less than the server they measure. All state belongs to the connection's event loop, except what
 * the fixture sets and reads.
 */
public final class BotClient extends ByteToMessageDecoder {
    private static final long TICK_NANOS = 50_000_000;
    private static final int TICKS_PER_SECOND = 20;

    /** Vanilla's walking speed in blocks per tick. */
    private static final double WALK = 0.2158;

    /** On average so many ticks lie between two jumps. */
    private static final int JUMP_INTERVAL = 60;

    /** Heights above the ground during one of vanilla's jumps, one per tick. */
    private static final double[] JUMP =
            {0.42, 0.7532, 1.0013, 1.1661, 1.2492, 1.1767, 1.0244, 0.7967, 0.4952, 0.1212};

    private static final float CHUNKS_PER_TICK = 25;
    private static final int VIEW_DISTANCE = 32;

    private static final IntSet LOGIN = ClientProtocol.ids(LoginProtocols.CLIENTBOUND_TEMPLATE.details(),
            LoginPacketTypes.CLIENTBOUND_LOGIN_COMPRESSION, LoginPacketTypes.CLIENTBOUND_LOGIN_FINISHED,
            LoginPacketTypes.CLIENTBOUND_LOGIN_DISCONNECT);

    private static final IntSet CONFIGURATION = ClientProtocol.ids(
            ConfigurationProtocols.CLIENTBOUND_TEMPLATE.details(),
            ConfigurationPacketTypes.CLIENTBOUND_SELECT_KNOWN_PACKS,
            ConfigurationPacketTypes.CLIENTBOUND_FINISH_CONFIGURATION, CommonPacketTypes.CLIENTBOUND_PING,
            CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE, CommonPacketTypes.CLIENTBOUND_DISCONNECT);

    private static final IntSet GAME = ClientProtocol.ids(GameProtocols.CLIENTBOUND_TEMPLATE.details(),
            CommonPacketTypes.CLIENTBOUND_PING, CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE,
            CommonPacketTypes.CLIENTBOUND_DISCONNECT, GamePacketTypes.CLIENTBOUND_PLAYER_POSITION,
            GamePacketTypes.CLIENTBOUND_CHUNK_BATCH_FINISHED, GamePacketTypes.CLIENTBOUND_BLOCK_CHANGED_ACK,
            GamePacketTypes.CLIENTBOUND_PLAYER_COMBAT_KILL, GamePacketTypes.CLIENTBOUND_RESPAWN);

    private final int index;
    private final String name;
    private final ClientProtocol protocol;
    private final BotTraffic traffic;
    private final double radius;
    private final InetSocketAddress address;
    private final SplittableRandom random;

    private final Inflater inflater = new Inflater();

    /** The first bytes of a compressed packet, which are enough for its ID. */
    private final byte[] head = new byte[VarInt.MAX_VARINT_SIZE];
    private ProtocolInfo<?> inbound = LoginProtocols.CLIENTBOUND;
    private ProtocolInfo<?> outbound = HandshakeProtocols.SERVERBOUND;

    /** The packets of the current phase to decode. */
    private IntSet answered = LOGIN;
    private boolean isCompressed;

    /** When bytes last arrived, by {@code nanoTime}; 0 before the first. */
    private long lastRead;

    private PositionMoveRotation position = new PositionMoveRotation(Vec3.ZERO, Vec3.ZERO, 0, 0);
    private boolean isPlaced;
    private boolean isLoaded;
    private int tick;
    private double goalX;
    private double goalZ;
    private double ground;

    /** The next height of {@link #JUMP}, or -1 on the ground. */
    private int jump = -1;
    private int sequence;

    /** When the block break began that is not yet acknowledged, by {@code nanoTime}; 0: none. */
    private long probeSent;

    /** The block to let go of in the next tick. */
    private @Nullable BlockPos probed;

    /** Network ID of the mob to hit next, 0: none. */
    private volatile int target;
    private volatile boolean isTravelling;

    /** Why the connection ended, if it did. */
    private volatile @Nullable String failure;

    /** Null until {@link #connect}. */
    private volatile @Nullable Channel channel;

    /** @param radius of the crowd's area around the origin, in blocks */
    public BotClient(int index, ClientProtocol protocol, BotTraffic traffic, double radius,
                     InetSocketAddress address) {
        this.index = index;
        this.name = "Bot" + index;
        this.protocol = protocol;
        this.traffic = traffic;
        this.radius = radius;
        this.address = address;
        this.random = new SplittableRandom(index * 7919L + 17);
    }

    public String name() {
        return this.name;
    }

    public void connect(EventLoopGroup group) {
        ChannelFuture connecting = new Bootstrap().group(group).channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true).handler(this).connect(this.address);
        this.channel = connecting.channel();
        connecting.addListener(result -> {
            if (!result.isSuccess()) {
                this.failure = "could not connect: " + result.cause();
            }
        });
    }

    public void disconnect() {
        Channel channel = this.channel;
        if (channel != null) {
            channel.close();
        }
    }

    /** Fails the run once the connection has ended. */
    public void checkConnection() {
        String reason = this.failure;
        check(reason == null, () -> this.name + ": " + reason);
    }

    /** Hits the entity with this network ID in its next tick. */
    public void attack(int entity) {
        this.target = entity;
    }

    /** From now on it goes where nobody has been: what it feels then says nothing about the crowd. */
    public void leaveCrowd() {
        this.isTravelling = true;
    }

    // Vanilla marks the packet's constructor as its own; there is no other way to say hello.
    @SuppressWarnings("deprecation")
    @Override
    public void channelActive(ChannelHandlerContext context) {
        this.send(context, new ClientIntentionPacket(SharedConstants.getCurrentVersion().protocolVersion(),
                this.address.getHostString(), this.address.getPort(), ClientIntent.LOGIN));
        this.outbound = LoginProtocols.SERVERBOUND;
        this.send(context, new ServerboundHelloPacket(this.name, UUIDUtil.createOfflinePlayerUUID(this.name)));
        context.flush();
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) throws Exception {
        if (this.failure == null) {
            this.failure = "connection closed";
        }
        super.channelInactive(context);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
        this.failure = "client error: " + cause;
        cause.printStackTrace();
        context.close();
    }

    @Override
    protected void handlerRemoved0(ChannelHandlerContext context) {
        this.inflater.end();
    }

    @Override
    protected void decode(ChannelHandlerContext context, ByteBuf input, List<Object> out) throws DataFormatException {
        long now = System.nanoTime();
        if (this.isLoaded && this.lastRead != 0) {
            this.delays().gap(now - this.lastRead);
        }
        this.lastRead = now;

        int start = input.readerIndex();
        int packets = 0;
        while (input.isReadable()) {
            int mark = input.readerIndex();
            int length = frameLength(input);
            if (length < 0 || input.readableBytes() < length) {
                input.readerIndex(mark);
                break;
            }

            int end = input.readerIndex() + length;
            this.readFrame(context, input.slice(input.readerIndex(), length));
            input.readerIndex(end);
            packets++;
        }
        this.traffic.received(packets, input.readerIndex() - start);
        context.flush();
    }

    /** The length before each frame, of three bytes at most, or -1 while it is incomplete. */
    private static int frameLength(ByteBuf input) {
        int length = 0;
        for (int shift = 0; shift < 21; shift += 7) {
            if (!input.isReadable()) {
                return -1;
            }

            byte next = input.readByte();
            length |= (next & 127) << shift;
            if (!VarInt.hasContinuationBit(next)) {
                return length;
            }
        }
        throw new IllegalStateException("frame length wider than 21 bits");
    }

    private void readFrame(ChannelHandlerContext context, ByteBuf frame) throws DataFormatException {
        int size = this.isCompressed ? VarInt.read(frame) : 0;
        int body = frame.readerIndex();
        int wireBytes = frame.readableBytes();
        if (size == 0) {
            int id = VarInt.read(frame);
            this.count(id, wireBytes);
            if (this.answered.contains(id)) {
                this.handle(context, frame.readerIndex(body));
            }
            return;
        }

        try {
            // Inflates just the ID: nearly every compressed packet is a chunk that the bot has no use for.
            this.inflater.setInput(frame.nioBuffer());
            int length = this.inflater.inflate(this.head);
            int id = VarInt.read(Unpooled.wrappedBuffer(this.head, 0, length));
            this.count(id, wireBytes);
            if (!this.answered.contains(id)) {
                return;
            }

            byte[] packet = Arrays.copyOf(this.head, size);
            while (length < size) {
                length += this.inflater.inflate(packet, length, size - length);
            }
            this.handle(context, Unpooled.wrappedBuffer(packet));
        } finally {
            this.inflater.reset();
        }
    }

    private void count(int id, int bytes) {
        if (this.isLoaded) {
            this.traffic.census().add(id, bytes);
        }
    }

    private void handle(ChannelHandlerContext context, ByteBuf body) {
        switch (this.inbound.codec().decode(body)) {
            case ClientboundLoginCompressionPacket _ -> this.isCompressed = true;
            case ClientboundLoginFinishedPacket _ -> this.beginConfiguration(context);
            case ClientboundSelectKnownPacks packs ->
                    this.send(context, new ServerboundSelectKnownPacks(packs.knownPacks()));
            case ClientboundFinishConfigurationPacket _ -> this.beginGame(context);
            case ClientboundKeepAlivePacket alive ->
                    this.send(context, new ServerboundKeepAlivePacket(alive.getId()));
            case ClientboundPingPacket ping -> this.send(context, new ServerboundPongPacket(ping.getId()));
            case ClientboundPlayerPositionPacket placement -> this.place(context, placement);
            case ClientboundChunkBatchFinishedPacket _ -> {
                this.send(context, new ServerboundChunkBatchReceivedPacket(CHUNKS_PER_TICK));
                if (!this.isLoaded && this.isPlaced) {
                    this.isLoaded = true;
                    this.send(context, new ServerboundPlayerLoadedPacket());
                }
            }
            case ClientboundPlayerCombatKillPacket _ -> this.send(context, new ServerboundClientCommandPacket(
                    ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
            case ClientboundRespawnPacket _ -> {
                // Another dimension or another life: it plays on once it has its first chunks there.
                this.isPlaced = false;
                this.isLoaded = false;
                this.probed = null;
                this.probeSent = 0;
            }
            case ClientboundBlockChangedAckPacket acknowledgement -> {
                if (this.probeSent != 0 && acknowledgement.sequence() >= this.sequence) {
                    this.delays().acknowledged(System.nanoTime() - this.probeSent);
                    this.probeSent = 0;
                }
            }
            case ClientboundLoginDisconnectPacket refusal -> this.failure = "refused: " + refusal.reason();
            case ClientboundDisconnectPacket kick -> this.failure = "kicked: " + kick.reason().getString();
            default -> {
            }
        }
    }

    private void beginConfiguration(ChannelHandlerContext context) {
        this.send(context, ServerboundLoginAcknowledgedPacket.INSTANCE);
        this.inbound = ConfigurationProtocols.CLIENTBOUND;
        this.outbound = ConfigurationProtocols.SERVERBOUND;
        this.answered = CONFIGURATION;
        ClientInformation usual = ClientInformation.createDefault();
        this.send(context, new ServerboundClientInformationPacket(new ClientInformation(usual.language(),
                VIEW_DISTANCE, usual.chatVisibility(), usual.chatColors(), usual.modelCustomisation(),
                usual.mainHand(), usual.textFilteringEnabled(), usual.allowsListing(), usual.particleStatus())));
    }

    private void beginGame(ChannelHandlerContext context) {
        this.send(context, ServerboundFinishConfigurationPacket.INSTANCE);
        this.inbound = this.protocol.clientbound();
        this.outbound = this.protocol.serverbound();
        this.answered = GAME;
        // Like those of real clients, the clocks of the bots have no common phase.
        context.executor().scheduleAtFixedRate(() -> this.tick(context), this.random.nextLong(TICK_NANOS), TICK_NANOS,
                TimeUnit.NANOSECONDS);
    }

    private void place(ChannelHandlerContext context, ClientboundPlayerPositionPacket placement) {
        this.position = PositionMoveRotation.calculateAbsolute(this.position, placement.change(),
                placement.relatives());
        Vec3 at = this.position.position();
        this.send(context, new ServerboundAcceptTeleportationPacket(placement.id(), at.x, at.y, at.z,
                this.position.yRot(), this.position.xRot()));
        if (this.isPlaced) {
            this.traffic.corrected();
        }
        this.isPlaced = true;
        this.ground = at.y;
        this.jump = -1;
        this.chooseGoal();
    }

    private BotTraffic.Delays delays() {
        return this.isTravelling ? this.traffic.travellers() : this.traffic.crowd();
    }

    private void chooseGoal() {
        this.goalX = this.random.nextDouble(-this.radius, this.radius);
        this.goalZ = this.random.nextDouble(-this.radius, this.radius);
    }

    /** One client tick: a step towards the goal, the fight and the block probe, closed by the packet for its end. */
    private void tick(ChannelHandlerContext context) {
        if (!this.isLoaded || !context.channel().isActive()) {
            return;
        }

        this.tick++;
        this.step(context);

        int hit = this.target;
        if (hit != 0) {
            this.target = 0;
            this.send(context, new ServerboundAttackPacket(hit));
            this.send(context, ServerboundPunchPacket.INSTANCE);
        }

        BlockPos held = this.probed;
        if (held != null) {
            this.send(context, new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, held, Direction.DOWN));
            this.probed = null;
        }
        if ((this.tick + this.index) % TICKS_PER_SECOND == 0 && this.probeSent == 0) {
            this.probe(context);
        }

        this.send(context, ServerboundClientTickEndPacket.INSTANCE);
        context.flush();
    }

    private void step(ChannelHandlerContext context) {
        Vec3 from = this.position.position();
        double stepX = this.goalX - from.x;
        double stepZ = this.goalZ - from.z;
        // Who travels stays where they arrive: the way back is long.
        double distance = this.isTravelling ? 0 : Math.hypot(stepX, stepZ);
        float yaw = this.position.yRot();
        if (distance < WALK) {
            this.chooseGoal();
            stepX = 0;
            stepZ = 0;
        } else {
            stepX *= WALK / distance;
            stepZ *= WALK / distance;
            yaw = (float) Math.toDegrees(Math.atan2(stepZ, stepX)) - 90;
        }

        if (this.jump < 0 && !this.isTravelling && this.random.nextInt(JUMP_INTERVAL) == 0) {
            this.jump = 0;
        }
        double height = this.jump >= 0 ? JUMP[this.jump] : 0;
        Vec3 to = new Vec3(from.x + stepX, this.ground + height, from.z + stepZ);
        this.position = new PositionMoveRotation(to, Vec3.ZERO, yaw, 0);
        this.send(context, new ServerboundMovePlayerPacket.PosRot(to.x, to.y, to.z, yaw, 0, this.jump < 0, false));
        if (this.jump >= 0 && ++this.jump == JUMP.length) {
            this.jump = -1;
        }
    }

    /** Begins to break the block below. */
    private void probe(ChannelHandlerContext context) {
        Vec3 at = this.position.position();
        BlockPos below = BlockPos.containing(at.x, this.ground, at.z).below();
        this.probed = below;
        this.probeSent = System.nanoTime();
        this.sequence++;
        this.send(context, new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, below, Direction.UP, this.sequence));
    }

    private void send(ChannelHandlerContext context, Packet<?> packet) {
        ByteBuf body = context.alloc().buffer();
        try {
            encode(this.outbound, body, packet);
            ByteBuf frame = context.alloc().buffer(body.readableBytes() + 4);
            VarInt.write(frame, body.readableBytes() + (this.isCompressed ? 1 : 0));
            if (this.isCompressed) {
                // A length of zero before compression: the body follows as it is.
                frame.writeByte(0);
            }
            context.write(frame.writeBytes(body), context.voidPromise());
        } finally {
            body.release();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends PacketListener> void encode(ProtocolInfo<T> protocol, ByteBuf output, Packet<?> packet) {
        protocol.codec().encode(output, (Packet<? super T>) packet);
    }
}
