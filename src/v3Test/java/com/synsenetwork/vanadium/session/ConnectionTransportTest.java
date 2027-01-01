package com.synsenetwork.vanadium.session;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.session.PacketOutput.Admission;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketDecoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.ProtocolInfoBuilder;
import net.minecraft.network.protocol.SimpleUnboundProtocol;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The output on a real {@link Connection} with vanilla's pipeline, on a channel whose event loop the test runs. */
final class ConnectionTransportTest {
    /** Every packet is compressed. */
    private static final int COMPRESSION_THRESHOLD = 1;

    /** Of the play phase only what the tests send, as the rest needs Minecraft's registries. */
    private static final SimpleUnboundProtocol<ClientGamePacketListener, FriendlyByteBuf> PROTOCOL =
            ProtocolInfoBuilder.clientboundProtocol(ConnectionProtocol.PLAY, builder -> builder.addPacket(
                    GamePacketTypes.CLIENTBOUND_BLOCK_CHANGED_ACK, ClientboundBlockChangedAckPacket.STREAM_CODEC));

    /** Reaches vanilla's private members by reflection where {@code ConnectionMixin} does as part of the class. */
    private static final class PlayConnection extends Connection implements ConnectionAccess {
        private PlayConnection() {
            super(PacketFlow.SERVERBOUND);
        }

        @Override
        public @Nullable PacketOutput vanadium$output() {
            return null;
        }

        @Override
        public void vanadium$write(Packet<?> packet) {
            try {
                Method write = Connection.class.getDeclaredMethod("doSendPacket", Packet.class,
                        ChannelFutureListener.class, boolean.class);
                write.setAccessible(true);
                write.invoke(this, packet, null, false);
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
        private Object pendingActions() {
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

    /** A channel that takes its time to close, as one that lingers does. */
    private static final class SlowClose extends ChannelOutboundHandlerAdapter {
        private @Nullable ChannelHandlerContext context;
        private @Nullable ChannelPromise promise;

        @Override
        public void close(ChannelHandlerContext context, ChannelPromise promise) {
            this.context = context;
            this.promise = promise;
        }

        private void finish() {
            Objects.requireNonNull(this.context, "Nobody closed the channel")
                    .close(Objects.requireNonNull(this.promise));
        }
    }

    private final ProtocolInfo<ClientGamePacketListener> protocol = PROTOCOL.bind(FriendlyByteBuf::new);
    private final PlayConnection connection = new PlayConnection();
    private final EmbeddedChannel channel = openChannel(this.connection);

    private static EmbeddedChannel openChannel(Connection connection) {
        return new EmbeddedChannel(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel channel) {
                Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null);
                connection.configurePacketHandler(channel.pipeline());
            }
        });
    }

    private PacketOutput open(long stallNanos) {
        this.connection.setupOutboundProtocol(this.protocol);
        this.connection.setupCompression(COMPRESSION_THRESHOLD, true);
        return ConnectionTransport.open(this.connection, this.channel,
                new OutputLimits(16, 1 << 20, 16, 1 << 20, stallNanos));
    }

    private static PacketGroup acks(int... sequences) {
        Packet<?>[] packets = new Packet<?>[sequences.length];
        for (int i = 0; i < sequences.length; i++) {
            packets[i] = new ClientboundBlockChangedAckPacket(sequences[i]);
        }
        return PacketGroup.ofSmall(packets);
    }

    private void setWritable(boolean writable) {
        this.channel.unsafe().outboundBuffer().setUserDefinedWritability(1, writable);
        this.channel.runPendingTasks();
    }

    /** What a vanilla client decodes from the bytes sent so far. */
    private List<Object> received() {
        EmbeddedChannel client = new EmbeddedChannel(new Varint21FrameDecoder(null),
                new CompressionDecoder(COMPRESSION_THRESHOLD, true), new PacketDecoder<>(this.protocol));
        for (ByteBuf bytes = this.channel.readOutbound(); bytes != null; bytes = this.channel.readOutbound()) {
            client.writeInbound(bytes);
        }

        List<Object> packets = new ArrayList<>();
        for (Object packet = client.readInbound(); packet != null; packet = client.readInbound()) {
            packets.add(packet);
        }
        client.finishAndReleaseAll();
        return packets;
    }

    @Test
    void writesThroughVanillasEncoderAndCompression() {
        PacketOutput output = this.open(Long.MAX_VALUE);
        output.tryAppend(acks(1, 300));
        output.tryAppend(acks(2));
        this.channel.runPendingTasks();
        assertEquals(List.<Object>copyOf(acks(1, 300, 2).packets()), this.received());
    }

    @Test
    void continuesWhenTheSocketIsWritableAgain() {
        PacketOutput output = this.open(Long.MAX_VALUE);
        this.setWritable(false);
        output.tryAppend(acks(1));
        this.channel.runPendingTasks();
        assertEquals(List.of(), this.received());

        this.setWritable(true);
        assertEquals(List.<Object>copyOf(acks(1).packets()), this.received());
    }

    @Test
    void disconnectsAStalledClientAndSaysWhy() {
        PacketOutput output = this.open(1);
        this.setWritable(false);
        output.tryAppend(acks(1));
        this.channel.runPendingTasks();

        // The timer, and then the turn it asks for.
        this.channel.advanceTimeBy(1, TimeUnit.SECONDS);
        this.channel.runPendingTasks();
        this.channel.runPendingTasks();
        assertFalse(this.channel.isOpen());
        assertNotNull(this.connection.getDisconnectionDetails());
        assertEquals(Admission.CLOSED, output.tryAppend(acks(2)));
    }

    /** Vanilla's disconnect would wait on the event loop for what only the event loop can do. */
    @Test
    void doesNotWaitForAStalledClientsChannelToClose() {
        SlowClose slowClose = new SlowClose();
        this.channel.pipeline().addFirst(slowClose);
        PacketOutput output = this.open(1);
        this.setWritable(false);
        output.tryAppend(acks(1));
        this.channel.runPendingTasks();

        this.channel.advanceTimeBy(1, TimeUnit.SECONDS);
        this.channel.runPendingTasks();
        this.channel.runPendingTasks();
        // A turn that waited would have failed: Netty refuses to block an event loop on its own work.
        this.channel.checkException();
        assertTrue(this.channel.isOpen());
        assertTrue(output.isClosed());

        // The reason is there before the channel is closed, and the end of the channel does not replace it.
        DisconnectionDetails details = this.connection.getDisconnectionDetails();
        assertNotNull(details);
        assertTrue(details.reason().getString().startsWith("The client has not read what it was sent for "));
        slowClose.finish();
        this.channel.runPendingTasks();
        assertFalse(this.channel.isOpen());
        assertSame(details, this.connection.getDisconnectionDetails());
    }

    /** The server thread can be held while it runs what waited for the connection. */
    @Test
    void writesWhileAnotherThreadHoldsThePendingActions() {
        PacketOutput output = this.open(Long.MAX_VALUE);
        output.tryAppend(acks(1, 2));
        Thread eventLoop = Thread.ofPlatform().daemon().name("event loop").unstarted(this.channel::runPendingTasks);
        synchronized (this.connection.pendingActions()) {
            eventLoop.start();
            Threads.join(eventLoop, Duration.ofSeconds(10));
        }
        this.channel.checkException();
        assertEquals(List.<Object>copyOf(acks(1, 2).packets()), this.received());
    }

    @Test
    void closesWithTheConnection() {
        PacketOutput output = this.open(Long.MAX_VALUE);
        this.channel.close();
        this.channel.runPendingTasks();
        assertTrue(output.isClosed());
    }

    @Test
    void leavesThePipelineAsItWasWhenOnlyTheOutputEnds() {
        this.connection.setupOutboundProtocol(this.protocol);
        List<String> before = this.channel.pipeline().names();
        PacketOutput output = ConnectionTransport.open(this.connection, this.channel, OutputLimits.DEFAULT);
        output.close();
        this.channel.runPendingTasks();
        assertTrue(this.channel.isOpen());
        assertEquals(before, this.channel.pipeline().names());
    }

    @Test
    void rejectsTheChannelOfAnotherConnection() {
        Connection other = new PlayConnection();
        assertThrows(IllegalArgumentException.class,
                () -> ConnectionTransport.open(other, this.channel, OutputLimits.DEFAULT));
    }

    /** Vanilla's encoder knows nothing of an acknowledgement that waits. */
    @Test
    void onlyAcknowledgementsOfTheClientsLevelReachTheEncoder() {
        PacketOutput output = this.open(Long.MAX_VALUE);
        SessionRoute before = new SessionRoute(1, 1, 1);
        SessionRoute after = new SessionRoute(1, 2, 2);
        PredictionReceipts receipts = new PredictionReceipts(output, before, 4, () -> { });
        this.setWritable(false);
        PredictedAction old = new PredictedAction(before, 50, List.of());
        receipts.receive(old);
        receipts.complete(old, PacketGroup.EMPTY);

        receipts.forgetBefore(after);
        receipts.resetRoute(after, acks(0));
        PredictedAction current = new PredictedAction(after, 1, List.of());
        receipts.receive(current);
        receipts.complete(current, PacketGroup.EMPTY);
        this.setWritable(true);
        assertEquals(List.<Object>copyOf(acks(0, 1).packets()), this.received());
    }
}
