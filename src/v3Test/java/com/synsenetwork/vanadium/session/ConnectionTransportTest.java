package com.synsenetwork.vanadium.session;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.session.PacketOutput.Admission;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.CipherDecoder;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.PacketDecoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.ProtocolInfoBuilder;
import net.minecraft.network.protocol.SimpleUnboundProtocol;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.util.Crypt;
import net.minecraft.util.CryptException;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
            ProtocolInfoBuilder.clientboundProtocol(ConnectionProtocol.PLAY, builder -> builder
                    .addPacket(GamePacketTypes.CLIENTBOUND_BLOCK_CHANGED_ACK,
                            ClientboundBlockChangedAckPacket.STREAM_CODEC)
                    .addPacket(GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC,
                            ClientboundEntityPositionSyncPacket.STREAM_CODEC));

    /** Vanilla's default. Nothing here is that long. */
    private static final int USUAL_THRESHOLD = 256;
    private static final int UNCOMPRESSED = -1;

    /** In place of a pairing, whose motion doesn't change any more. */
    private record Motion(SharedPacket<ClientboundEntityPositionSyncPacket> shared) implements SharedMarker {
        private static Motion of(int entity) {
            return new Motion(new SharedPacket<>(new ClientboundEntityPositionSyncPacket(entity,
                    PositionPath.of(new Vec3(entity, 64.0, -entity)), 10.0F, 20.0F, true)));
        }

        @Override
        public SharedPacket<ClientboundEntityPositionSyncPacket> atWrite() {
            return this.shared;
        }

        @Override
        public PacketType<ClientboundEntityPositionSyncPacket> type() {
            return GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC;
        }
    }

    /** Keeps what gets to the socket, buffer by buffer. */
    private static final class SocketTap extends ChannelOutboundHandlerAdapter {
        private final List<Integer> bufferBytes = new ArrayList<>();

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            this.bufferBytes.add(((ByteBuf) message).readableBytes());
            context.write(message, promise);
        }
    }

    /** Reaches vanilla's private members by reflection where {@code ConnectionMixin} does as part of the class. */
    private static final class PlayConnection extends Connection
            implements ConnectionAccess, MotionOutputAccess {
        private @Nullable ProtocolInfo<?> outboundProtocol;
        private int countedFrames;

        private PlayConnection() {
            super(PacketFlow.SERVERBOUND);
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
        return this.open(stallNanos, COMPRESSION_THRESHOLD);
    }

    private PacketOutput open(long stallNanos, int compressionThreshold) {
        this.connection.setupOutboundProtocol(this.protocol);
        this.connection.setupCompression(compressionThreshold, true);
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
        return this.received(this.channel, COMPRESSION_THRESHOLD, null);
    }

    /** @param key that the client and the server have agreed on, or null if they don't encrypt */
    private List<Object> received(EmbeddedChannel server, int compressionThreshold, @Nullable SecretKey key) {
        EmbeddedChannel client = new EmbeddedChannel(new Varint21FrameDecoder(null),
                new PacketDecoder<>(this.protocol));
        if (compressionThreshold >= 0) {
            client.pipeline().addAfter(client.pipeline().firstContext().name(), "decompress",
                    new CompressionDecoder(compressionThreshold, true));
        }
        if (key != null) {
            client.pipeline().addFirst(new CipherDecoder(cipher(Cipher.DECRYPT_MODE, key)));
        }
        for (ByteBuf bytes = server.readOutbound(); bytes != null; bytes = server.readOutbound()) {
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

    private static Cipher cipher(int mode, SecretKey key) {
        try {
            return Crypt.getCipher(mode, key);
        } catch (CryptException e) {
            throw new AssertionError(e);
        }
    }

    /** What is sent in {@link #sendMixed}, as the client gets it. */
    private static List<Object> mixed(Motion first, Motion second) {
        return List.of(new ClientboundBlockChangedAckPacket(1), first.shared().packet(), second.shared().packet(),
                new ClientboundBlockChangedAckPacket(2), first.shared().packet());
    }

    private static void sendMixed(PacketOutput output, EmbeddedChannel channel, Motion first, Motion second) {
        output.tryAppend(acks(1));
        output.tryAppend(PacketGroup.ofSmall(first, second));
        output.tryAppend(acks(2));
        output.tryAppend(PacketGroup.ofSmall(first));
        channel.runPendingTasks();
        channel.checkException();
    }

    @Test
    void writesSharedPacketsTogetherAndInOrderWithOthers() {
        PacketOutput output = this.open(Long.MAX_VALUE, USUAL_THRESHOLD);
        SocketTap tap = new SocketTap();
        this.channel.pipeline().addFirst(tap);
        sendMixed(output, this.channel, Motion.of(1), Motion.of(300));
        assertEquals(mixed(Motion.of(1), Motion.of(300)), this.received(this.channel, USUAL_THRESHOLD, null));
        assertEquals(4, tap.bufferBytes.size(), "the two between the others share a buffer");
        assertEquals(3, this.connection.countedFrames);
    }

    /** Byte for byte, with and without the field for compression. */
    @Test
    void sharedFramesAreWhatVanillaWrites() {
        for (int threshold : new int[] {UNCOMPRESSED, USUAL_THRESHOLD}) {
            assertEquals(this.bytesOfMixed(threshold, true), this.bytesOfMixed(threshold, false));
        }
    }

    /** @param framed false to have another mod's handler in the pipeline, which has to see each packet */
    private String bytesOfMixed(int threshold, boolean framed) {
        PlayConnection connection = new PlayConnection();
        EmbeddedChannel channel = openChannel(connection);
        connection.setupOutboundProtocol(this.protocol);
        connection.setupCompression(threshold, true);
        List<Object> seen = new ArrayList<>();
        if (!framed) {
            channel.pipeline().addAfter(HandlerNames.ENCODER, "another mod", new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                    seen.add(message);
                    context.write(message, promise);
                }
            });
        }

        Motion first = Motion.of(1);
        Motion second = Motion.of(300);
        sendMixed(ConnectionTransport.open(connection, channel, OutputLimits.DEFAULT), channel, first, second);
        assertEquals(framed ? 3 : 0, connection.countedFrames);
        assertEquals(framed ? List.of() : mixed(first, second), seen);

        StringBuilder bytes = new StringBuilder();
        for (ByteBuf buffer = channel.readOutbound(); buffer != null; buffer = channel.readOutbound()) {
            bytes.append(ByteBufUtil.hexDump(buffer));
            buffer.release();
        }
        channel.finishAndReleaseAll();
        return bytes.toString();
    }

    @Test
    void leavesSharedPacketsToVanillaIfItCompressesThem() {
        PacketOutput output = this.open(Long.MAX_VALUE);
        sendMixed(output, this.channel, Motion.of(1), Motion.of(300));
        assertEquals(mixed(Motion.of(1), Motion.of(300)), this.received());
        assertEquals(0, this.connection.countedFrames);
    }

    /** The bytes that two clients share are encrypted for each of them, and not changed by that. */
    @Test
    void encryptsSharedPacketsForEachClient() throws CryptException {
        Motion first = Motion.of(1);
        Motion second = Motion.of(300);
        byte[] shared = first.shared().body(this.protocol);
        byte[] before = shared.clone();
        for (int i = 0; i < 2; i++) {
            SecretKey key = Crypt.generateSecretKey();
            PlayConnection connection = new PlayConnection();
            EmbeddedChannel channel = openChannel(connection);
            connection.setEncryptionKey(cipher(Cipher.DECRYPT_MODE, key), cipher(Cipher.ENCRYPT_MODE, key));
            connection.setupOutboundProtocol(this.protocol);
            connection.setupCompression(USUAL_THRESHOLD, true);
            sendMixed(ConnectionTransport.open(connection, channel, OutputLimits.DEFAULT), channel, first, second);
            assertEquals(3, connection.countedFrames);
            assertEquals(mixed(first, second), this.received(channel, USUAL_THRESHOLD, key));
            channel.finishAndReleaseAll();
        }
        assertSame(shared, first.shared().body(this.protocol), "it is encoded once");
        assertArrayEquals(before, shared);
    }

    /** The client is gone, or a later packet of the group is broken, while frames wait for the end of the turn. */
    @Test
    void releasesFramesOfATurnThatDoesNotEndWell() {
        UnpooledByteBufAllocator allocator = new UnpooledByteBufAllocator(false);
        this.channel.config().setAllocator(allocator);
        PacketOutput output = this.open(Long.MAX_VALUE, USUAL_THRESHOLD);
        SharedMarker closing = new SharedMarker() {
            @Override
            public SharedPacket<?> atWrite() {
                ConnectionTransportTest.this.channel.close();
                return Motion.of(2).shared();
            }

            @Override
            public PacketType<ClientboundEntityPositionSyncPacket> type() {
                return GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC;
            }
        };
        output.tryAppend(PacketGroup.ofSmall(Motion.of(1), closing));
        this.channel.runPendingTasks();
        assertTrue(output.isClosed());
        this.assertNothingRetained(allocator);
    }

    @Test
    void releasesFramesInFrontOfABrokenPacket() {
        UnpooledByteBufAllocator allocator = new UnpooledByteBufAllocator(false);
        this.channel.config().setAllocator(allocator);
        PacketOutput output = this.open(Long.MAX_VALUE, USUAL_THRESHOLD);
        SharedMarker broken = new SharedMarker() {
            @Override
            public SharedPacket<?> atWrite() {
                throw new IllegalStateException("broken motion");
            }

            @Override
            public PacketType<ClientboundEntityPositionSyncPacket> type() {
                return GamePacketTypes.CLIENTBOUND_ENTITY_POSITION_SYNC;
            }
        };
        output.tryAppend(PacketGroup.ofSmall(Motion.of(1), broken));
        // Netty's loops log what a task throws and go on. Depending on its version, this one hands it on.
        try {
            this.channel.runPendingTasks();
        } catch (IllegalStateException e) {
            assertEquals("broken motion", e.getMessage());
        }
        this.channel.runPendingTasks();
        assertTrue(output.isClosed());
        this.assertNothingRetained(allocator);
    }

    private void assertNothingRetained(UnpooledByteBufAllocator allocator) {
        this.channel.releaseOutbound();
        assertEquals(0, allocator.metric().usedHeapMemory());
        assertEquals(0, allocator.metric().usedDirectMemory());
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
