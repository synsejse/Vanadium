package com.synsenetwork.vanadium.session;

import com.synsenetwork.vanadium.live.Threads;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketDecoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.server.network.EventLoopGroupHolder;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The stream of a real connection with vanilla's pipeline, mostly on a channel whose event loop the test runs. */
final class PacketStreamTest {
    private static final int UNCOMPRESSED = -1;

    /** From one byte on every packet is compressed, and with vanilla's default only a long one. */
    private static final int ALL_COMPRESSED = 1;
    private static final int USUAL_THRESHOLD = 256;

    /** In place of the stream's own limit, and more small packets than fit into it. */
    private static final long LIMIT_BYTES = 64 << 10;
    private static final int TOO_MANY = 10_000;

    /** A socket that takes nothing. */
    private static final class FullSocket extends ChannelOutboundHandlerAdapter {
        @Override
        public void flush(ChannelHandlerContext context) {
        }
    }

    /** A channel whose event loop can be shut down, as far as new tasks can tell. Those it has still run. */
    private static final class StoppableChannel extends SerialChannel {
        private boolean stopped;

        private StoppableChannel(PlayConnection connection) {
            super(connection);
        }

        @Override
        public EventLoop eventLoop() {
            EventLoop loop = super.eventLoop();
            if (!this.stopped) {
                return loop;
            }

            return (EventLoop) Proxy.newProxyInstance(EventLoop.class.getClassLoader(),
                    new Class<?>[] {EventLoop.class}, (_, method, arguments) -> {
                        if (method.getName().equals("execute")) {
                            throw new RejectedExecutionException("stopped");
                        }
                        try {
                            return method.invoke(loop, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    /** Sends and queues itself again in each turn, as a thread that never stops would. */
    private static final class Refill implements Runnable {
        /** Ends a test that would hang otherwise. */
        private static final int MAX_RUNS = 1000;

        private final PacketStream stream;
        private int runs;

        private Refill(PacketStream stream) {
            this.stream = stream;
        }

        @Override
        public void run() {
            this.runs++;
            if (this.runs < MAX_RUNS) {
                this.stream.send(motion(this.runs + 1), null, false);
                this.stream.execute(this);
            }
        }
    }

    private final ProtocolInfo<ClientGamePacketListener> protocol =
            PlayConnection.PROTOCOL.bind(FriendlyByteBuf::new);
    private final PlayConnection connection = new PlayConnection();
    private final EmbeddedChannel channel = this.connection.openChannel();

    private PacketStream openLimited(PlayConnection connection, Channel channel) {
        connection.setupOutboundProtocol(this.protocol);
        return new PacketStream(connection, channel, LIMIT_BYTES);
    }

    private PacketStream open(int compressionThreshold) {
        this.connection.setupOutboundProtocol(this.protocol);
        this.connection.setupCompression(compressionThreshold, true);
        return new PacketStream(this.connection, this.channel);
    }

    @AfterEach
    void close() {
        this.channel.finishAndReleaseAll();
    }

    private static ClientboundSetEntityMotionPacket motion(int entity) {
        return new ClientboundSetEntityMotionPacket(entity, new Vec3(0.25, -0.5, 1.5));
    }

    private static Packet<?> ack(int sequence) {
        return new ClientboundBlockChangedAckPacket(sequence);
    }

    /** One of each kind: with frames, without, in a bundle, and too long for a frame that isn't compressed. */
    private static List<Packet<?>> mixed() {
        return List.of(motion(1), new ClientboundMoveEntityPacket.Rot(300, (byte) 5, (byte) -5, true), ack(7),
                new ClientboundBundlePacket(List.of(motion(2), new ClientboundRemoveEntitiesPacket(4, 5))),
                new ClientboundRemoveEntitiesPacket(6), motion(3),
                new ClientboundRemoveEntitiesPacket(IntStream.range(0, 400).toArray()),
                new ClientboundEntityPositionSyncPacket(8, PositionPath.of(new Vec3(1.0, 64.0, -1.0)), 10.0F, 20.0F,
                        true));
    }

    private static String bytes(EmbeddedChannel channel) {
        StringBuilder bytes = new StringBuilder();
        for (ByteBuf buffer = channel.readOutbound(); buffer != null; buffer = channel.readOutbound()) {
            bytes.append(ByteBufUtil.hexDump(buffer));
            buffer.release();
        }
        return bytes.toString();
    }

    /** The entities of the motion that a vanilla client has got, and the acknowledged sequences below zero. */
    private List<Integer> received() {
        return this.received(this.channel);
    }

    private List<Integer> received(EmbeddedChannel server) {
        EmbeddedChannel client = new EmbeddedChannel(new Varint21FrameDecoder(null),
                new PacketDecoder<>(this.protocol));
        for (ByteBuf bytes = server.readOutbound(); bytes != null; bytes = server.readOutbound()) {
            client.writeInbound(bytes);
        }

        List<Integer> received = new ArrayList<>();
        for (Object packet = client.readInbound(); packet != null; packet = client.readInbound()) {
            received.add(packet instanceof ClientboundBlockChangedAckPacket ack
                    ? -ack.sequence() : ((ClientboundSetEntityMotionPacket) packet).id());
        }
        client.finishAndReleaseAll();
        return received;
    }

    @Test
    void writesTheBytesThatVanillaDoes() {
        for (int threshold : new int[] {UNCOMPRESSED, ALL_COMPRESSED, USUAL_THRESHOLD}) {
            PlayConnection vanilla = new PlayConnection();
            EmbeddedChannel expected = vanilla.openChannel();
            vanilla.setupOutboundProtocol(this.protocol);
            vanilla.setupCompression(threshold, true);
            mixed().forEach(vanilla::send);

            PlayConnection connection = new PlayConnection();
            EmbeddedChannel actual = connection.openChannel();
            connection.setupOutboundProtocol(this.protocol);
            connection.setupCompression(threshold, true);
            PacketStream stream = new PacketStream(connection, actual);
            mixed().forEach(packet -> stream.send(packet, null, false));
            stream.flush();
            actual.runPendingTasks();
            actual.checkException();

            String bytes = bytes(expected);
            assertFalse(bytes.isEmpty());
            assertEquals(bytes, bytes(actual), "compressed from " + threshold + " bytes on");
            expected.finishAndReleaseAll();
            actual.finishAndReleaseAll();
        }
    }

    @Test
    void writesBroadcastsInOneBufferWithTheFlush() {
        PacketStream stream = this.open(UNCOMPRESSED);
        for (int entity = 1; entity <= 3; entity++) {
            stream.send(motion(entity), null, false);
        }
        this.channel.runPendingTasks();
        assertTrue(this.channel.outboundMessages().isEmpty());

        stream.flush();
        this.channel.runPendingTasks();
        assertEquals(1, this.channel.outboundMessages().size());
        assertEquals(List.of(1, 2, 3), this.received());
    }

    @Test
    void encodesABroadcastOnce() {
        Packet<?> packet = motion(1);
        SharedPacket<?> first = SharedPacket.ofSent(packet);
        assertNotNull(first);
        assertSame(first, SharedPacket.ofSent(packet));
        byte[] body = first.body(this.protocol);
        assertSame(body, first.body(this.protocol));

        SharedPacket<?> equal = SharedPacket.ofSent(motion(1));
        assertNotNull(equal);
        assertNotSame(first, equal);
        assertArrayEquals(body, equal.body(this.protocol));
        assertNull(SharedPacket.ofSent(ack(1)), "only one client gets an acknowledgement");
    }

    /** Vanilla's encoder fails again, and reports it to the connection. */
    @Test
    void leavesAPacketThatCannotBeEncodedToVanilla() {
        PacketStream stream = this.open(UNCOMPRESSED);
        Packet<?> broken = new ClientboundSetEntityMotionPacket(1, null);
        assertNull(new SharedPacket<>(broken).body(this.protocol));
        assertFalse(stream.addFrame(new SharedPacket<>(broken)));
    }

    /** A turn of the output comes neither before what was sent ahead of it, nor after what was sent behind it. */
    @Test
    void keepsTheOrderOfPacketsAndTurns() {
        PacketStream stream = this.open(UNCOMPRESSED);
        PacketOutput output =
                ConnectionTransport.open(this.connection, this.channel, stream, OutputLimits.DEFAULT);
        this.channel.runPendingTasks();

        stream.send(motion(1), null, false);
        stream.send(ack(2), null, false);
        output.tryAppend(PacketGroup.ofSmall(ack(3)));
        stream.send(motion(4), null, false);
        stream.execute(() -> output.tryAppend(PacketGroup.ofSmall(ack(5))));
        stream.send(motion(6), null, true);
        this.channel.runPendingTasks();
        assertEquals(List.of(1, -2, -3, 4, 6, -5), this.received());
    }

    @Test
    void whatTheEventLoopSendsComesAfterWhatWasSentBefore() {
        PacketStream stream = this.open(UNCOMPRESSED);
        stream.send(motion(1), null, false);
        stream.beforeDirect(ack(2));
        this.connection.vanadium$writeSent(ack(2), null);
        stream.send(motion(3), null, true);
        this.channel.runPendingTasks();
        assertEquals(List.of(1, -2, 3), this.received());
    }

    @Test
    void othersOfTheEventLoopGetTheirTurn() {
        PacketStream stream = this.open(UNCOMPRESSED);
        List<Integer> sent = IntStream.rangeClosed(1, PacketStream.TURN_FRAMES + 1).boxed().toList();
        sent.forEach(entity -> stream.send(motion(entity), null, false));
        stream.flush();

        List<Integer> writtenBefore = new ArrayList<>();
        this.channel.eventLoop().execute(() -> writtenBefore.add(this.channel.outboundMessages().size()));
        this.channel.runPendingTasks();
        assertEquals(List.of(1), writtenBefore, "the other task did not run between two turns");
        assertEquals(2, this.channel.outboundMessages().size(), "the rest was not written in a second turn");
        assertEquals(sent, this.received());
    }

    /** What the event loop sends itself waits only for what is ahead of it, and the flush is for what is behind. */
    @Test
    void keepsAFlushForWhatIsSentDuringADirectPacket() {
        PacketStream stream = this.open(UNCOMPRESSED);
        this.channel.eventLoop().execute(() -> {
            stream.beforeDirect(ack(1));
            this.connection.vanadium$writeSent(ack(1), null);
        });
        stream.execute(() -> stream.send(motion(2), null, true));
        this.channel.runPendingTasks();
        assertEquals(List.of(-1, 2), this.received());
    }

    @Test
    void tellsListenersWhatBecameOfTheirPacket() {
        PacketStream stream = this.open(UNCOMPRESSED);
        List<Boolean> written = new ArrayList<>();
        stream.send(motion(1), future -> written.add(future.isSuccess()), false);
        this.channel.runPendingTasks();
        assertEquals(List.of(), written);

        stream.flush();
        this.channel.runPendingTasks();
        assertEquals(List.of(true), written);

        this.channel.close();
        this.channel.runPendingTasks();
        stream.send(motion(2), future -> written.add(future.isSuccess()), true);
        this.channel.runPendingTasks();
        assertEquals(List.of(true, false), written);
    }

    @Test
    void retainsNothingForAClosedChannel() {
        UnpooledByteBufAllocator allocator = new UnpooledByteBufAllocator(false);
        this.channel.config().setAllocator(allocator);
        PacketStream stream = this.open(UNCOMPRESSED);
        stream.send(motion(1), null, false);
        stream.execute(this.channel::close);
        stream.send(motion(2), null, false);
        stream.send(ack(3), null, true);
        this.channel.runPendingTasks();

        this.channel.releaseOutbound();
        assertEquals(0, allocator.metric().usedHeapMemory());
        assertEquals(0, allocator.metric().usedDirectMemory());
    }

    /** The task at the end may not leave anything to a later one, which would meet another protocol's encoder. */
    @Test
    void writesEverythingBeforeItEnds() {
        PacketStream stream = this.open(UNCOMPRESSED);
        List<Integer> sent = new ArrayList<>();
        for (int entity = 1; entity <= 2 * PacketStream.TURN_FRAMES; entity++) {
            sent.add(entity);
            stream.send(motion(entity), null, false);
        }
        stream.end();
        // In the place of vanilla's task that replaces the encoder.
        this.channel.eventLoop().execute(this.channel::flush);
        this.channel.runPendingTasks();
        assertEquals(sent, this.received());

        // From a thread that still had the stream.
        stream.send(motion(1), null, false);
        this.channel.runPendingTasks();
        this.channel.flush();
        assertEquals(List.of(1), this.received());
    }

    /** Vanilla's encoder goes with such a packet. Frames that came after it would be of the wrong protocol. */
    @Test
    void framesNothingAfterAPacketThatEndsTheProtocol() {
        PacketStream stream = this.open(UNCOMPRESSED);
        assertTrue(stream.addFrame(new SharedPacket<>(motion(1))));
        stream.beforePipeline(new TestPacket(2, true));
        assertFalse(stream.addFrame(new SharedPacket<>(motion(3))));

        this.channel.flush();
        assertEquals(List.of(1), this.received());
    }

    private static String reason(PlayConnection connection) {
        DisconnectionDetails details = connection.getDisconnectionDetails();
        assertNotNull(details, "the connection ended without a reason");
        return details.reason().getString();
    }

    /** The event loop of one client stands still, and that of the other writes everything. */
    @Test
    void closesOnlyTheConnectionThatFallsBehind() {
        PacketStream stalled = this.openLimited(this.connection, this.channel);
        PlayConnection other = new PlayConnection();
        EmbeddedChannel otherChannel = other.openChannel();
        PacketStream current = this.openLimited(other, otherChannel);

        List<Integer> sent = new ArrayList<>();
        for (int entity = 1; entity <= TOO_MANY; entity++) {
            Packet<?> motion = motion(entity);
            stalled.send(motion, null, true);
            current.send(motion, null, true);
            sent.add(entity);
            assertTrue(stalled.pendingBytes() <= LIMIT_BYTES, "the backlog outgrew its limit");
            otherChannel.runPendingTasks();
        }

        assertFalse(this.channel.isOpen());
        assertTrue(reason(this.connection).startsWith("More than "));
        assertTrue(otherChannel.isOpen());
        assertEquals(sent, this.received(otherChannel));
        otherChannel.finishAndReleaseAll();
    }

    @Test
    void closesAConnectionWhoseSocketTakesNothing() {
        PacketStream stream = this.openLimited(this.connection, this.channel);
        this.channel.pipeline().addFirst(new FullSocket());
        for (int i = 0; i < TOO_MANY && stream.isOpen(); i++) {
            stream.send(motion(i), null, true);
            this.channel.runPendingTasks();
        }
        assertFalse(this.channel.isOpen());
        assertTrue(reason(this.connection).startsWith("More than "));
    }

    /** Nobody flushes, but the socket has room. */
    @Test
    void flushesBeforeItGivesUpAConnection() {
        PacketStream stream = this.openLimited(this.connection, this.channel);
        List<Integer> sent = new ArrayList<>();
        for (int entity = 1; entity <= TOO_MANY; entity++) {
            sent.add(entity);
            stream.send(motion(entity), null, false);
            stream.execute(() -> { });
            this.channel.runPendingTasks();
        }
        assertTrue(this.channel.isOpen());
        this.channel.flush();
        assertEquals(sent, this.received());
    }

    @Test
    void tellsEachListenerOnceWhenTheConnectionFallsBehind() {
        PacketStream stream = this.openLimited(this.connection, this.channel);
        int[] told = new int[TOO_MANY];
        for (int i = 0; i < TOO_MANY; i++) {
            int index = i;
            stream.send(motion(i), future -> {
                assertFalse(future.isSuccess());
                told[index]++;
            }, false);
        }
        this.channel.runPendingTasks();
        assertFalse(this.channel.isOpen());
        assertArrayEquals(IntStream.generate(() -> 1).limit(TOO_MANY).toArray(), told);

        assertThrows(RejectedExecutionException.class, () -> stream.execute(() -> { }));
        assertEquals(0, stream.pendingBytes());
    }

    /** A task that was taken runs although the connection is closed before its turn. One that is refused never does. */
    @Test
    void runsATaskOnceOrRejectsIt() {
        PacketStream stream = this.openLimited(this.connection, this.channel);
        int[] runs = new int[1];
        int taken = 0;
        boolean rejected = false;
        for (int i = 0; i < TOO_MANY && !rejected; i++) {
            try {
                stream.execute(() -> runs[0]++);
                taken++;
            } catch (RejectedExecutionException _) {
                rejected = true;
            }
        }
        assertTrue(rejected);
        assertFalse(stream.isOpen());
        assertTrue(this.channel.isOpen(), "the sender can be a turn worker, which closes nothing");

        this.channel.runPendingTasks();
        assertFalse(this.channel.isOpen());
        assertTrue(reason(this.connection).startsWith("More than "));
        assertEquals(taken, runs[0]);
    }

    @Test
    void tellsAListenerWhosePacketNobodyFlushed() {
        PacketStream stream = this.open(UNCOMPRESSED);
        List<Boolean> written = new ArrayList<>();
        stream.send(motion(1), future -> written.add(future.isSuccess()), false);
        this.channel.close();
        this.channel.runPendingTasks();
        assertEquals(List.of(false), written);

        stream.send(motion(2), future -> written.add(future.isSuccess()), false);
        this.channel.runPendingTasks();
        assertEquals(List.of(false, false), written);
    }

    @Test
    void tellsEverybodyThatTheEventLoopIsShutDown() {
        PlayConnection connection = new PlayConnection();
        StoppableChannel channel = new StoppableChannel(connection);
        PacketStream stream = this.openLimited(connection, channel);
        List<Integer> failed = new ArrayList<>();
        stream.send(motion(1), _ -> failed.add(1), false);
        channel.stopped = true;
        stream.send(motion(2), _ -> failed.add(2), true);
        stream.send(motion(3), _ -> failed.add(3), true);
        stream.send(motion(4), null, true);
        assertEquals(List.of(1, 2, 3), failed);
        assertTrue(reason(connection).contains("shut down"));
        assertThrows(RejectedExecutionException.class, () -> stream.execute(() -> failed.add(4)));

        channel.stopped = false;
        channel.finishAndReleaseAll();
        assertEquals(List.of(1, 2, 3), failed);
    }

    /** Closing the channel can still run what the event loop had taken, and that may find the second task, too. */
    @Test
    void runsOrRejectsATaskOnceTheEventLoopIsShutDown() {
        PlayConnection connection = new PlayConnection();
        StoppableChannel channel = new StoppableChannel(connection);
        PacketStream stream = this.openLimited(connection, channel);
        int[] runs = new int[2];
        stream.execute(() -> runs[0]++);
        channel.stopped = true;
        boolean rejected = false;
        try {
            stream.execute(() -> runs[1]++);
        } catch (RejectedExecutionException _) {
            rejected = true;
        }

        channel.runPendingTasks();
        assertEquals(1, runs[0]);
        assertEquals(rejected ? 0 : 1, runs[1]);
        channel.stopped = false;
        channel.finishAndReleaseAll();
        assertEquals(rejected ? 0 : 1, runs[1]);
    }

    @Test
    void rejectsATaskThatNobodyRuns() {
        PlayConnection connection = new PlayConnection();
        StoppableChannel channel = new StoppableChannel(connection);
        PacketStream stream = this.openLimited(connection, channel);
        channel.stopped = true;
        int[] runs = new int[1];
        assertThrows(RejectedExecutionException.class, () -> stream.execute(() -> runs[0]++));
        channel.stopped = false;
        channel.finishAndReleaseAll();
        assertEquals(0, runs[0]);
    }

    /** The sender of a task can be a turn worker. Whoever flushes next is not. */
    @Test
    void aRejectedTaskLeavesListenersToTheNextFlush() {
        PlayConnection connection = new PlayConnection();
        StoppableChannel channel = new StoppableChannel(connection);
        PacketStream stream = this.openLimited(connection, channel);
        int[] told = new int[1];
        stream.send(motion(1), _ -> told[0]++, false);
        channel.stopped = true;
        assertThrows(RejectedExecutionException.class, () -> stream.execute(() -> { }));
        assertEquals(0, told[0]);
        assertTrue(channel.isOpen());

        stream.flush();
        assertEquals(1, told[0]);
        assertFalse(channel.isOpen());
        assertEquals(0, stream.pendingBytes(), "what was abandoned is still charged");
        channel.stopped = false;
        channel.finishAndReleaseAll();
        assertEquals(1, told[0]);
    }

    /** The turn that reaches the task would be another one, which the event loop doesn't take any more. */
    @Test
    void runsATakenTaskWhenTheEventLoopStopsBetweenTurns() {
        PlayConnection connection = new PlayConnection();
        StoppableChannel channel = new StoppableChannel(connection);
        connection.setupOutboundProtocol(this.protocol);
        PacketStream stream = new PacketStream(connection, channel);
        for (int i = 0; i < PacketStream.TURN_FRAMES; i++) {
            stream.send(motion(i), null, false);
        }
        int[] runs = new int[1];
        stream.execute(() -> runs[0]++);
        channel.stopped = true;
        channel.runPendingTasks();
        assertEquals(1, runs[0]);
        channel.stopped = false;
        channel.finishAndReleaseAll();
    }

    @Test
    void aFailedTaskTakesNothingWithIt() {
        PacketStream stream = this.open(UNCOMPRESSED);
        stream.send(motion(1), null, false);
        stream.execute(() -> {
            throw new IllegalStateException("on purpose");
        });
        stream.send(motion(2), null, true);
        this.channel.runPendingTasks();
        assertEquals(List.of(1, 2), this.received());
    }

    /** What the client would get next builds on the packet that is missing. */
    @Test
    void aPacketThatFailsEndsTheConnection() {
        PacketStream stream = this.open(UNCOMPRESSED);
        List<Boolean> written = new ArrayList<>();
        Packet<ClientGamePacketListener> failing = new Packet<>() {
            @Override
            public PacketType<ClientboundSetEntityMotionPacket> type() {
                return GamePacketTypes.CLIENTBOUND_SET_ENTITY_MOTION;
            }

            @Override
            public void handle(ClientGamePacketListener listener) {
                throw new UnsupportedOperationException("Nobody receives it");
            }

            @Override
            public boolean isTerminal() {
                throw new IllegalStateException("on purpose");
            }
        };
        stream.send(failing, future -> written.add(future.isSuccess()), true);
        this.channel.runPendingTasks();
        assertEquals(List.of(false), written);
        assertFalse(this.channel.isOpen());
        assertTrue(reason(this.connection).contains("on purpose"));
    }

    @Test
    void aDirectPacketWaitsOnlyForWhatWasSentBefore() {
        PacketStream stream = this.open(UNCOMPRESSED);
        Refill refill = new Refill(stream);
        int[] runsBefore = new int[1];
        // Direct packets come from a task of the event loop, here from one ahead of the stream's turns.
        this.channel.eventLoop().execute(() -> {
            stream.beforeDirect(ack(2));
            runsBefore[0] = refill.runs;
            refill.runs = Refill.MAX_RUNS;
            this.connection.vanadium$writeSent(ack(2), null);
        });
        stream.send(motion(1), null, false);
        stream.execute(refill);
        this.channel.runPendingTasks();
        assertEquals(1, runsBefore[0]);

        this.channel.flush();
        assertEquals(List.of(1, -2), this.received().subList(0, 2));
    }

    @Test
    void theEndWaitsOnlyForWhatWasSentBefore() {
        PacketStream stream = this.open(UNCOMPRESSED);
        Refill refill = new Refill(stream);
        stream.execute(refill);
        stream.end();
        int[] runsAtEnd = new int[1];
        this.channel.eventLoop().execute(() -> {
            runsAtEnd[0] = refill.runs;
            refill.runs = Refill.MAX_RUNS;
        });
        this.channel.runPendingTasks();
        assertTrue(runsAtEnd[0] > 0 && runsAtEnd[0] < Refill.MAX_RUNS, () -> runsAtEnd[0] + " runs before the end");
    }

    /**
     * Runs {@code body} with the server's end of a channel that has an event loop of its own.
     *
     * @param receiver gets the packets at the client's end
     */
    private void withClient(PlayConnection connection, ChannelHandler receiver, Consumer<Channel> body) {
        CompletableFuture<Channel> accepted = new CompletableFuture<>();
        EventLoopGroupHolder local = EventLoopGroupHolder.local();
        Channel listening = new ServerBootstrap().group(local.eventLoopGroup()).channel(local.serverChannelCls())
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        connection.install(channel);
                        channel.pipeline().addFirst(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext context) {
                                // The connection learns of its channel in here.
                                context.fireChannelActive();
                                accepted.complete(context.channel());
                            }
                        });
                    }
                }).bind(LocalAddress.ANY).syncUninterruptibly().channel();
        try {
            Channel client = new Bootstrap().group(local.eventLoopGroup()).channel(local.channelCls())
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel channel) {
                            channel.pipeline().addLast(new Varint21FrameDecoder(null),
                                    new PacketDecoder<>(PacketStreamTest.this.protocol), receiver);
                        }
                    }).connect(listening.localAddress()).syncUninterruptibly().channel();
            Channel server = accepted.orTimeout(10, TimeUnit.SECONDS).join();
            connection.setupOutboundProtocol(this.protocol);
            body.accept(server);
            client.close().syncUninterruptibly();
        } finally {
            listening.close().syncUninterruptibly();
        }
    }

    /** What a flush and a turn that ends both missed would never be written. */
    @Test
    void losesNothingWhileThreadsRace() {
        int threads = 4;
        int rounds = 5_000;
        Queue<Integer> received = new ConcurrentLinkedQueue<>();
        CountDownLatch missing = new CountDownLatch(threads * rounds);
        PlayConnection connection = new PlayConnection();
        ChannelHandler receiver = new SimpleChannelInboundHandler<ClientboundSetEntityMotionPacket>() {
            @Override
            protected void channelRead0(ChannelHandlerContext context, ClientboundSetEntityMotionPacket packet) {
                received.add(packet.id());
                missing.countDown();
            }
        };
        this.withClient(connection, receiver, server -> {
            PacketStream stream = new PacketStream(connection, server);
            Threads.runTogether(threads, Duration.ofSeconds(30), thread -> {
                for (int i = 0; i < rounds; i++) {
                    stream.send(motion(thread * rounds + i), null, i % 7 == 0 || i == rounds - 1);
                }
            });
            Threads.await(missing, () -> missing.getCount() + " packets were not written");
        });

        int[] next = new int[threads];
        for (int entity : received) {
            int thread = entity / rounds;
            assertEquals(next[thread]++, entity % rounds, "the order of thread " + thread);
        }
    }

    /** The event loop stands still until the connection has fallen behind, so many threads find that out at once. */
    @Test
    void tellsEachListenerOnceWhileThreadsRace() {
        int threads = 4;
        int rounds = 2_000;
        AtomicIntegerArray told = new AtomicIntegerArray(threads * rounds);
        AtomicInteger toldElsewhere = new AtomicInteger();
        CountDownLatch missing = new CountDownLatch(threads * rounds);
        PlayConnection connection = new PlayConnection();
        this.withClient(connection, new ChannelInboundHandlerAdapter(), server -> {
            PacketStream stream = new PacketStream(connection, server, LIMIT_BYTES);
            CountDownLatch gate = new CountDownLatch(1);
            try {
                server.eventLoop().execute(() -> Threads.await(gate));
                Threads.runTogether(threads, Duration.ofSeconds(8), thread -> {
                    for (int i = 0; i < rounds; i++) {
                        int index = thread * rounds + i;
                        stream.send(motion(index), _ -> {
                            told.incrementAndGet(index);
                            if (!server.eventLoop().inEventLoop()) {
                                toldElsewhere.incrementAndGet();
                            }
                            missing.countDown();
                        }, i % 7 == 0);
                    }
                });
                assertFalse(stream.isOpen());
                assertTrue(stream.pendingBytes() <= LIMIT_BYTES);
            } finally {
                gate.countDown();
            }
            Threads.await(missing, () -> missing.getCount() + " listeners heard nothing");
            assertTrue(server.closeFuture().awaitUninterruptibly(10, TimeUnit.SECONDS));
            server.eventLoop().submit(() -> { }).syncUninterruptibly();
        });

        assertEquals(0, toldElsewhere.get(), "a listener that disconnects would wait for the stalled event loop");
        assertTrue(reason(connection).startsWith("More than "));
        for (int i = 0; i < told.length(); i++) {
            assertEquals(1, told.get(i), "listener " + i);
        }
    }
}
