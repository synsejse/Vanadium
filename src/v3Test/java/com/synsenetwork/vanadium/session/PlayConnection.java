package com.synsenetwork.vanadium.session;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.ProtocolInfoBuilder;
import net.minecraft.network.protocol.SimpleUnboundProtocol;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBundleDelimiterPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * The server's end of a real {@link Connection} with vanilla's pipeline. It reaches vanilla's private members by
 * reflection where {@code ConnectionMixin} does as part of the class. Vanilla's own {@code send} stays vanilla's.
 */
final class PlayConnection extends Connection implements ConnectionAccess, MotionOutputAccess {
    /** Of the play phase only what the tests send, as the rest needs Minecraft's registries. */
    static final SimpleUnboundProtocol<ClientGamePacketListener, FriendlyByteBuf> PROTOCOL =
            ProtocolInfoBuilder.clientboundProtocol(ConnectionProtocol.PLAY, builder -> builder
                    .withBundlePacket(GamePacketTypes.CLIENTBOUND_BUNDLE, ClientboundBundlePacket::new,
                            new ClientboundBundleDelimiterPacket())
                    .addPacket(GamePacketTypes.CLIENTBOUND_BLOCK_CHANGED_ACK,
                            ClientboundBlockChangedAckPacket.STREAM_CODEC)
                    .addPacket(GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC,
                            ClientboundEntityPositionSyncPacket.STREAM_CODEC)
                    .addPacket(GamePacketTypes.CLIENTBOUND_MOVE_ENTITY_ROT,
                            ClientboundMoveEntityPacket.Rot.STREAM_CODEC)
                    .addPacket(GamePacketTypes.CLIENTBOUND_REMOVE_ENTITIES,
                            ClientboundRemoveEntitiesPacket.STREAM_CODEC)
                    .addPacket(GamePacketTypes.CLIENTBOUND_SET_ENTITY_MOTION,
                            ClientboundSetEntityMotionPacket.STREAM_CODEC));

    private @Nullable ProtocolInfo<?> outboundProtocol;
    int countedFrames;

    PlayConnection() {
        super(PacketFlow.SERVERBOUND);
    }

    /** Puts vanilla's handlers and this connection into a new channel. */
    void install(Channel channel) {
        Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null);
        this.configurePacketHandler(channel.pipeline());
    }

    /** A channel whose event loop the test runs. */
    EmbeddedChannel openChannel() {
        return new SerialChannel(this);
    }

    /** An output in a stream of its own. */
    PacketOutput open(Channel channel, OutputLimits limits) {
        return ConnectionTransport.open(this, channel, new PacketStream(this, channel), limits);
    }

    @Override
    public void setupOutboundProtocol(ProtocolInfo<?> protocol) {
        this.outboundProtocol = protocol;
        super.setupOutboundProtocol(protocol);
    }

    @Override
    public @Nullable ProtocolInfo<?> vanadium$outboundProtocol() {
        return this.outboundProtocol;
    }

    @Override
    public void vanadium$countFrame() {
        this.countedFrames++;
    }

    @Override
    public @Nullable PacketOutput vanadium$output() {
        return null;
    }

    @Override
    public void vanadium$write(Packet<?> packet) {
        this.vanadium$writeSent(packet, null);
    }

    @Override
    public void vanadium$writeSent(Packet<?> packet, @Nullable ChannelFutureListener listener) {
        try {
            Method write = Connection.class.getDeclaredMethod("doSendPacket", Packet.class,
                    ChannelFutureListener.class, boolean.class);
            write.setAccessible(true);
            write.invoke(this, packet, listener, false);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public void vanadium$setDisconnectionDetails(DisconnectionDetails details) {
        try {
            field("disconnectionDetails").set(this, details);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** What {@link Connection#send} locks. */
    Object pendingActions() {
        try {
            return field("pendingActions").get(this);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = Connection.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
