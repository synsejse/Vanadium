package com.synsenetwork.vanadium.live;

import com.synsenetwork.vanadium.live.ClientView.Status;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.DecoderException;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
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
import net.minecraft.network.protocol.cookie.CookiePacketTypes;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.handshake.ClientIntent;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.network.protocol.handshake.HandshakeProtocols;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.ClientboundLoginCompressionPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
import net.minecraft.network.protocol.login.LoginPacketTypes;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundLoginAcknowledgedPacket;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.net.InetSocketAddress;
import java.util.Set;

/**
 * The client's end of the protocol: it goes through login and configuration, also when the server asks for another
 * configuration during the game, answers what a client must answer, and hands what it is told of the world to the
 * {@link ClientView}. Framing and compression are vanilla's own handlers. It decodes only the packets it has a use for.
 * A packet that needs an answer it doesn't have ends the connection with that reason. All of it runs on the client's
 * event loop.
 */
final class ClientSession extends SimpleChannelInboundHandler<ByteBuf> {
    private static final String FRAME_DECODER = "frame_decoder";
    private static final String FRAME_ENCODER = "frame_encoder";

    private static final float CHUNKS_PER_TICK = 25;

    /** In chunks. */
    private static final int VIEW_DISTANCE = 8;

    /** Neither in creative mode nor an operator. */
    private static final GameProtocols.Context PLAYER = new GameProtocols.Context() {
        @Override
        public boolean hasInfiniteMaterials() {
            return false;
        }

        @Override
        public boolean canUseCommandBlocks() {
            return false;
        }
    };

    private static final IntSet LOGIN = ids(LoginProtocols.CLIENTBOUND_TEMPLATE.details(),
            LoginPacketTypes.CLIENTBOUND_HELLO, LoginPacketTypes.CLIENTBOUND_CUSTOM_QUERY,
            LoginPacketTypes.CLIENTBOUND_LOGIN_COMPRESSION, LoginPacketTypes.CLIENTBOUND_LOGIN_FINISHED,
            LoginPacketTypes.CLIENTBOUND_LOGIN_DISCONNECT, CookiePacketTypes.CLIENTBOUND_COOKIE_REQUEST);

    private static final IntSet CONFIGURATION = ids(ConfigurationProtocols.CLIENTBOUND_TEMPLATE.details(),
            ConfigurationPacketTypes.CLIENTBOUND_SELECT_KNOWN_PACKS,
            ConfigurationPacketTypes.CLIENTBOUND_FINISH_CONFIGURATION,
            ConfigurationPacketTypes.CLIENTBOUND_CODE_OF_CONDUCT, CommonPacketTypes.CLIENTBOUND_PING,
            CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE, CommonPacketTypes.CLIENTBOUND_DISCONNECT,
            CommonPacketTypes.CLIENTBOUND_RESOURCE_PACK_PUSH, CommonPacketTypes.CLIENTBOUND_TRANSFER,
            CookiePacketTypes.CLIENTBOUND_COOKIE_REQUEST);

    private static final IntSet GAME = ids(GameProtocols.CLIENTBOUND_TEMPLATE.details(),
            CommonPacketTypes.CLIENTBOUND_PING, CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE,
            CommonPacketTypes.CLIENTBOUND_DISCONNECT, CommonPacketTypes.CLIENTBOUND_RESOURCE_PACK_PUSH,
            CommonPacketTypes.CLIENTBOUND_TRANSFER, CookiePacketTypes.CLIENTBOUND_COOKIE_REQUEST,
            GamePacketTypes.CLIENTBOUND_START_CONFIGURATION, GamePacketTypes.CLIENTBOUND_LOGIN,
            GamePacketTypes.CLIENTBOUND_RESPAWN, GamePacketTypes.CLIENTBOUND_PLAYER_POSITION,
            GamePacketTypes.CLIENTBOUND_CHUNK_BATCH_FINISHED, GamePacketTypes.CLIENTBOUND_ADD_ENTITY,
            GamePacketTypes.CLIENTBOUND_MOVE_ENTITY_POS, GamePacketTypes.CLIENTBOUND_MOVE_ENTITY_POS_ROT,
            GamePacketTypes.CLIENTBOUND_MOVE_ENTITY_ROT, GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC,
            GamePacketTypes.CLIENTBOUND_TELEPORT_ENTITY, GamePacketTypes.CLIENTBOUND_SET_ENTITY_MOTION,
            GamePacketTypes.CLIENTBOUND_REMOVE_ENTITIES, GamePacketTypes.CLIENTBOUND_TAKE_ITEM_ENTITY,
            GamePacketTypes.CLIENTBOUND_BLOCK_UPDATE, GamePacketTypes.CLIENTBOUND_SECTION_BLOCKS_UPDATE,
            GamePacketTypes.CLIENTBOUND_BLOCK_CHANGED_ACK);

    /** Decoded as well while the client {@linkplain #watchMenus watches} menus. */
    private static final IntSet MENUS = ids(GameProtocols.CLIENTBOUND_TEMPLATE.details(),
            GamePacketTypes.CLIENTBOUND_OPEN_SCREEN, GamePacketTypes.CLIENTBOUND_CONTAINER_SET_CONTENT,
            GamePacketTypes.CLIENTBOUND_CONTAINER_SET_SLOT, GamePacketTypes.CLIENTBOUND_SET_CURSOR_ITEM,
            GamePacketTypes.CLIENTBOUND_CONTAINER_CLOSE);

    private final String name;
    private final InetSocketAddress address;
    private final RegistryAccess registries;
    private final ClientView view;

    private ProtocolInfo<?> inbound = LoginProtocols.CLIENTBOUND;
    private ProtocolInfo<?> outbound = HandshakeProtocols.SERVERBOUND;

    /** Network IDs of the current phase's packets to decode. */
    private IntSet wanted = LOGIN;

    /** Whether the server has placed the player, and sent chunks, since the game began or the last respawn. */
    private boolean isPlaced;
    private boolean hasChunks;

    ClientSession(String name, InetSocketAddress address, RegistryAccess registries, ClientView view) {
        this.name = name;
        this.address = address;
        this.registries = registries;
        this.view = view;
    }

    /** The network IDs of these packets in one phase of the protocol. */
    private static IntSet ids(ProtocolInfo.Details phase, PacketType<?>... types) {
        Set<PacketType<?>> wanted = Set.of(types);
        IntSet ids = new IntOpenHashSet();
        phase.listPackets((type, id) -> {
            if (wanted.contains(type)) {
                ids.add(id);
            }
        });
        if (ids.size() != wanted.size()) {
            throw new IllegalStateException("the protocol lacks some of " + wanted);
        }
        return ids;
    }

    /** Puts this session and the framing below it into a new connection. */
    void install(ChannelPipeline pipeline) {
        pipeline.addLast(FRAME_DECODER, new Varint21FrameDecoder(null))
                .addLast(FRAME_ENCODER, new Varint21LengthFieldPrepender())
                .addLast(this);
    }

    // Vanilla marks the packet's constructor as its own; there is no other way to say hello.
    @SuppressWarnings("deprecation")
    @Override
    public void channelActive(ChannelHandlerContext context) {
        this.send(context, new ClientIntentionPacket(SharedConstants.getCurrentVersion().protocolVersion(),
                this.address.getHostString(), this.address.getPort(), ClientIntent.LOGIN));
        this.outbound = LoginProtocols.SERVERBOUND;
        this.view.enter(Status.LOGIN);
        this.send(context, new ServerboundHelloPacket(this.name, UUIDUtil.createOfflinePlayerUUID(this.name)));
        context.flush();
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) {
        this.view.fail("the server closed the connection", null);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
        this.fail(context, "the client failed: " + cause, cause);
    }

    private void fail(ChannelHandlerContext context, String reason, @Nullable Throwable cause) {
        this.view.fail(reason, cause);
        context.close();
    }

    @Override
    protected void channelRead0(ChannelHandlerContext context, ByteBuf body) {
        // What was still on its way when the connection ended no longer counts.
        if (this.view.status() == Status.CLOSED || !this.wanted.contains(VarInt.read(body.duplicate()))) {
            return;
        }

        Packet<?> packet = this.inbound.codec().decode(body);
        if (body.isReadable()) {
            throw new DecoderException(packet.type() + " has " + body.readableBytes() + " bytes too many");
        }
        this.handle(context, packet);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext context) {
        context.flush();
    }

    private void handle(ChannelHandlerContext context, Packet<?> packet) {
        switch (packet) {
            case ClientboundCustomQueryPacket query ->
                    this.send(context, new ServerboundCustomQueryAnswerPacket(query.transactionId(), null));
            case ClientboundLoginCompressionPacket compression ->
                    compress(context.pipeline(), compression.getCompressionThreshold());
            case ClientboundLoginFinishedPacket _ -> this.beginConfiguration(context);
            case ClientboundSelectKnownPacks packs ->
                    this.send(context, new ServerboundSelectKnownPacks(packs.knownPacks()));
            case ClientboundFinishConfigurationPacket _ -> this.beginGame(context);
            case ClientboundStartConfigurationPacket _ -> this.returnToConfiguration(context);
            case ClientboundKeepAlivePacket alive ->
                    this.send(context, new ServerboundKeepAlivePacket(alive.getId()));
            case ClientboundPingPacket ping -> this.send(context, new ServerboundPongPacket(ping.getId()));
            case ClientboundLoginDisconnectPacket refusal ->
                    this.fail(context, "the server refused the login: " + refusal.reason().getString(), null);
            case ClientboundDisconnectPacket kick ->
                    this.fail(context, "the server kicked the player: " + kick.reason().getString(), null);
            case ClientboundRespawnPacket _ -> {
                this.isPlaced = false;
                this.hasChunks = false;
                this.view.observe(packet);
                this.view.enter(Status.LOADING);
            }
            case ClientboundPlayerPositionPacket placement -> {
                this.view.observe(packet);
                this.accept(context, placement.id());
                this.isPlaced = true;
                this.finishLoading(context);
            }
            case ClientboundChunkBatchFinishedPacket _ -> {
                this.send(context, new ServerboundChunkBatchReceivedPacket(CHUNKS_PER_TICK));
                this.hasChunks = true;
                this.finishLoading(context);
            }
            default -> {
                if (this.inbound.id() != ConnectionProtocol.PLAY || needsAnswer(packet)) {
                    throw new IllegalStateException("this client has no answer to " + packet.type());
                }
                this.view.observe(packet);
            }
        }
    }

    private static boolean needsAnswer(Packet<?> packet) {
        PacketType<?> type = packet.type();
        return type == CommonPacketTypes.CLIENTBOUND_RESOURCE_PACK_PUSH
                || type == CommonPacketTypes.CLIENTBOUND_TRANSFER
                || type == CookiePacketTypes.CLIENTBOUND_COOKIE_REQUEST;
    }

    /** The server compresses from the packet after this one on, and may say so only once. Negative: not at all. */
    private static void compress(ChannelPipeline pipeline, int threshold) {
        if (threshold >= 0) {
            pipeline.addAfter(FRAME_DECODER, "decompress", new CompressionDecoder(threshold, true));
            pipeline.addAfter(FRAME_ENCODER, "compress", new CompressionEncoder(threshold));
        }
    }

    private void beginConfiguration(ChannelHandlerContext context) {
        this.send(context, ServerboundLoginAcknowledgedPacket.INSTANCE);
        this.enterConfiguration();

        ClientInformation usual = ClientInformation.createDefault();
        this.send(context, new ServerboundClientInformationPacket(new ClientInformation(usual.language(),
                VIEW_DISTANCE, usual.chatVisibility(), usual.chatColors(), usual.modelCustomisation(),
                usual.mainHand(), usual.textFilteringEnabled(), usual.allowsListing(), usual.particleStatus())));
    }

    /**
     * Out of the game. Like vanilla's client, this one says nothing after the confirmation until the server does: the
     * server still has the client's settings.
     */
    private void returnToConfiguration(ChannelHandlerContext context) {
        this.send(context, ServerboundConfigurationAcknowledgedPacket.INSTANCE);
        this.isPlaced = false;
        this.hasChunks = false;
        this.view.leaveGame();
        this.enterConfiguration();
    }

    /** From the next packet on, in both directions. */
    private void enterConfiguration() {
        this.inbound = ConfigurationProtocols.CLIENTBOUND;
        this.outbound = ConfigurationProtocols.SERVERBOUND;
        this.wanted = CONFIGURATION;
        this.view.enter(Status.CONFIGURATION);
    }

    private void beginGame(ChannelHandlerContext context) {
        this.send(context, ServerboundFinishConfigurationPacket.INSTANCE);
        this.inbound = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(this.registries));
        this.outbound =
                GameProtocols.SERVERBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(this.registries), PLAYER);
        this.wanted = GAME;
        this.view.enter(Status.LOADING);
    }

    private void accept(ChannelHandlerContext context, int teleport) {
        PositionMoveRotation placement = this.view.placement();
        Vec3 at = placement.position();
        this.send(context, new ServerboundAcceptTeleportationPacket(teleport, at.x, at.y, at.z, placement.yRot(),
                placement.xRot()));
    }

    /** From the next packet on. In the game. */
    void watchMenus() {
        IntSet both = new IntOpenHashSet(GAME);
        both.addAll(MENUS);
        this.wanted = both;
    }

    /** From the next packet on. In the game. */
    void ignoreMenus() {
        this.wanted = GAME;
        this.view.forgetMenu();
    }

    /** Until the server hears this, it ignores what the player does. */
    private void finishLoading(ChannelHandlerContext context) {
        if (this.isPlaced && this.hasChunks && this.view.status() == Status.LOADING) {
            this.send(context, new ServerboundPlayerLoadedPacket());
            this.view.enter(Status.READY);
        }
    }

    /** Writes a packet of the current phase, without flushing. A failure to write ends the connection. */
    void send(ChannelHandlerContext context, Packet<?> packet) {
        ByteBuf body = context.alloc().buffer();
        try {
            encode(this.outbound, body, packet);
        } catch (RuntimeException e) {
            body.release();
            throw e;
        }
        context.write(body).addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
    }

    @SuppressWarnings("unchecked")
    private static <T extends PacketListener> void encode(ProtocolInfo<T> protocol, ByteBuf output, Packet<?> packet) {
        protocol.codec().encode(output, (Packet<? super T>) packet);
    }
}
