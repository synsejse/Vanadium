package com.synsenetwork.vanadium.live;

import com.mojang.authlib.GameProfile;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.UnconfiguredPipelineHandler;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundBundleDelimiterPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.EventLoopGroupHolder;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A real player, joined through PlayerList, with a client at the other end of an in-process channel. Packets cross
 * vanilla's framing, compression and codecs in both directions, on the event loop of either end, so to the server it is
 * a remote player. The client answers what a real one has to, and ticks whenever the server ticks the connection.
 * This does not test login, encryption, TCP or a graphical client.
 */
public final class TestPlayer implements AutoCloseable {
    private static final float CHUNKS_PER_TICK = 64;
    private static final int CONNECT_SECONDS = 10;

    private static final EventLoopGroup CLIENT_LOOP = new MultiThreadIoEventLoopGroup(1,
            Thread.ofPlatform().daemon().name(WindowCounters.CLIENT_THREADS, 0).factory(), LocalIoHandler.newFactory());

    /** What a client has to answer. */
    private static final IntSet ANSWERED = ClientProtocol.ids(GameProtocols.CLIENTBOUND_TEMPLATE.details(),
            CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE, GamePacketTypes.CLIENTBOUND_PLAYER_POSITION,
            GamePacketTypes.CLIENTBOUND_CHUNK_BATCH_FINISHED);

    /** Makes the player that joins, which may be one that watches itself, until a respawn replaces it. */
    @FunctionalInterface
    public interface Factory {
        ServerPlayer create(MinecraftServer server, ServerLevel level, GameProfile profile,
                            ClientInformation information);
    }

    /** Vanilla's, without a login: the connection goes straight to the play protocol. */
    private final class ServerPipeline extends ChannelInitializer<Channel> {
        @Override
        protected void initChannel(Channel channel) {
            Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null);
            channel.pipeline().replace("decoder", "inbound_config", new UnconfiguredPipelineHandler.Inbound());
            TestPlayer.this.connection.configurePacketHandler(channel.pipeline());
        }
    }

    /** Vanilla's as well, but its own at the end. */
    private final class ClientPipeline extends ChannelInitializer<Channel> {
        @Override
        protected void initChannel(Channel channel) {
            int threshold = TestPlayer.this.server.getCompressionThreshold();
            ChannelPipeline pipeline = channel.pipeline();
            pipeline.addLast(new Varint21FrameDecoder(null));
            if (threshold >= 0) {
                pipeline.addLast(new CompressionDecoder(threshold, true));
            }
            pipeline.addLast(new Varint21LengthFieldPrepender());
            if (threshold >= 0) {
                pipeline.addLast(new CompressionEncoder(threshold));
            }
            pipeline.addLast(new PacketEncoder<>(TestPlayer.this.protocol.serverbound()), new ClientEnd());
        }
    }

    /** The server's end of the connection, which also makes the client tick. */
    private final class ServerEnd extends Connection {
        private final CompletableFuture<Channel> active = new CompletableFuture<>();

        ServerEnd() {
            super(PacketFlow.SERVERBOUND);
        }

        Channel channel() {
            return this.active.join();
        }

        @Override
        public void channelActive(ChannelHandlerContext context) throws Exception {
            super.channelActive(context);
            this.active.complete(context.channel());
        }

        /** Only remote clients get chunks in batches that they acknowledge. */
        @Override
        public boolean isMemoryConnection() {
            return false;
        }

        @Override
        public void tick() {
            super.tick();
            if (this.isConnected()) {
                TestPlayer.this.client.writeAndFlush(ServerboundClientTickEndPacket.INSTANCE);
            }
        }
    }

    /** Keeps what arrives, if asked to, and answers it. */
    private final class ClientEnd extends SimpleChannelInboundHandler<ByteBuf> {
        @Override
        protected void channelRead0(ChannelHandlerContext context, ByteBuf body) {
            Queue<Packet<?>> received = TestPlayer.this.received;
            if (received == null && !ANSWERED.contains(VarInt.read(body.duplicate()))) {
                return;
            }

            Packet<?> packet = TestPlayer.this.protocol.clientbound().codec().decode(body);
            check(!body.isReadable(), () -> body.readableBytes() + " bytes left behind " + packet);
            if (received != null && !(packet instanceof ClientboundBundleDelimiterPacket)) {
                received.add(packet);
            }
            this.answer(context.channel(), packet);
        }

        private void answer(Channel channel, Packet<?> packet) {
            switch (packet) {
                case ClientboundPlayerPositionPacket placement -> {
                    PositionMoveRotation position = PositionMoveRotation.calculateAbsolute(
                            TestPlayer.this.clientPosition, placement.change(), placement.relatives());
                    TestPlayer.this.clientPosition = position;
                    Vec3 at = position.position();
                    channel.writeAndFlush(new ServerboundAcceptTeleportationPacket(placement.id(), at.x, at.y, at.z,
                            position.yRot(), position.xRot()));
                    TestPlayer.this.placements.incrementAndGet();
                }
                case ClientboundChunkBatchFinishedPacket _ ->
                        channel.writeAndFlush(new ServerboundChunkBatchReceivedPacket(CHUNKS_PER_TICK));
                case ClientboundKeepAlivePacket alive ->
                        channel.writeAndFlush(new ServerboundKeepAlivePacket(alive.getId()));
                default -> {
                }
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            if (TestPlayer.this.failure == null) {
                TestPlayer.this.failure = cause;
            }
        }
    }

    private final MinecraftServer server;
    private final ClientProtocol protocol;

    /** Null if the client keeps no packets. */
    private final @Nullable Queue<Packet<?>> received;
    private final AtomicLong placements = new AtomicLong();
    private volatile @Nullable Throwable failure;

    /** Where the client is; only its event loop uses this. */
    private PositionMoveRotation clientPosition;
    private final ServerEnd connection = new ServerEnd();
    private final Channel client;

    private TestPlayer(ServerLevel level, String name, Vec3 position, @Nullable Queue<Packet<?>> received,
                       Factory factory) {
        this.server = level.getServer();
        check(this.server.isSameThread(), "test players must join on the server thread");
        this.protocol = ClientProtocol.of(this.server.registryAccess());
        this.received = received;
        this.clientPosition = new PositionMoveRotation(position, Vec3.ZERO, 0, 0);
        this.client = this.connect();

        ServerPlayer joining = factory.create(this.server, level, new GameProfile(UUID.randomUUID(), name),
                ClientInformation.createDefault());
        joining.setPos(position);
        this.connection.setupCompression(this.server.getCompressionThreshold(), true);
        this.connection.setupOutboundProtocol(this.protocol.clientbound());
        this.server.getPlayerList().placeNewPlayer(this.connection, joining,
                CommonListenerCookie.createInitial(joining.getGameProfile(), false));
        this.server.getConnection().getConnections().add(this.connection);
        this.send(new ServerboundPlayerLoadedPacket());
    }

    /**
     * With a client that keeps what it receives. A packet it sends has reached the server before {@link #send} ends.
     */
    public static TestPlayer joinRecording(ServerLevel level, String name, Vec3 position) {
        return joinRecording(level, name, position, ServerPlayer::new);
    }

    public static TestPlayer joinRecording(ServerLevel level, String name, Vec3 position, Factory factory) {
        return new TestPlayer(level, name, position, new ConcurrentLinkedQueue<>(), factory);
    }

    /** With a client that only decodes what it has to answer, and costs a benchmark's server thread next to nothing. */
    public static TestPlayer joinAnswering(ServerLevel level, String name, Vec3 position) {
        return joinAnswering(level, name, position, ServerPlayer::new);
    }

    public static TestPlayer joinAnswering(ServerLevel level, String name, Vec3 position, Factory factory) {
        return new TestPlayer(level, name, position, null, factory);
    }

    /** The server's player, which a respawn replaces. */
    public ServerPlayer player() {
        return ((ServerGamePacketListenerImpl) this.connection.getPacketListener()).player;
    }

    /** What the client received, a bundle as its parts. Waits for everything the server has flushed until now. */
    public Queue<Packet<?>> packets() {
        Queue<Packet<?>> received = this.received;
        if (received == null) {
            throw new IllegalStateException("this client keeps no packets");
        }

        this.settle();
        return received;
    }

    /** How often the server placed the player: when it joined, then for every teleport and rejected move. */
    public long placements() {
        return this.placements.get();
    }

    /** The server handles it before its next tick, like any client's. */
    public void send(Packet<? super ServerGamePacketListener> packet) {
        check(this.connection.isConnected(), "test player is disconnected");
        this.client.eventLoop().execute(() -> {
            if (packet instanceof ServerboundMovePlayerPacket move) {
                this.follow(move);
            }
            this.client.writeAndFlush(packet);
        });
        if (this.received != null) {
            this.settle();
        }
    }

    private void follow(ServerboundMovePlayerPacket move) {
        Vec3 from = this.clientPosition.position();
        this.clientPosition = new PositionMoveRotation(
                new Vec3(move.getX(from.x), move.getY(from.y), move.getZ(from.z)), Vec3.ZERO,
                move.getYRot(this.clientPosition.yRot()), move.getXRot(this.clientPosition.xRot()));
    }

    /** Leaves the screen that the client shows after its player's death. */
    public void respawn() {
        this.send(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
    }

    @Override
    public void close() {
        check(this.server.isSameThread(), "test players must leave on the server thread");
        this.connection.disconnect(Component.literal("test completed"));
        this.connection.handleDisconnection();
        this.server.getConnection().getConnections().remove(this.connection);
        this.client.close();
    }

    /** Returns once everything flushed before, at either end, has arrived at the other. */
    private void settle() {
        // What one end answers has crossed after the second round.
        for (int round = 0; round < 2; round++) {
            this.connection.channel().eventLoop().submit(() -> {
            }).syncUninterruptibly();
            this.client.eventLoop().submit(() -> {
            }).syncUninterruptibly();
        }

        Throwable failure = this.failure;
        if (failure != null) {
            throw new IllegalStateException("the test client failed", failure);
        }
    }

    private Channel connect() {
        LocalAddress address = new LocalAddress(TestPlayer.class);
        Channel listening = new ServerBootstrap().group(EventLoopGroupHolder.local().eventLoopGroup())
                .channel(LocalServerChannel.class).childHandler(new ServerPipeline()).bind(address)
                .syncUninterruptibly().channel();
        Channel channel = new Bootstrap().group(CLIENT_LOOP).channel(LocalChannel.class)
                .handler(new ClientPipeline()).connect(address).syncUninterruptibly().channel();
        this.connection.active.orTimeout(CONNECT_SECONDS, TimeUnit.SECONDS).join();
        listening.close();
        return channel;
    }
}
