package com.synsenetwork.vanadium.session;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import net.minecraft.SharedConstants;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.ProtocolInfoBuilder;
import net.minecraft.network.protocol.SimpleUnboundProtocol;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.server.Bootstrap;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pings of a real connection on a channel whose event loop and clock the test runs. Nothing runs a server tick. */
final class PlayLivenessTest {
    /** Vanilla's, in milliseconds: between two pings, for an answer and for the end of the play phase. */
    private static final long INTERVAL = 15_000;

    /** What {@code runScheduledPendingTasks} says if no timer is set. */
    private static final long NO_TIMER = -1;

    /** The packets that end the phase and that ping, for vanilla's own encoder. */
    private static final SimpleUnboundProtocol<ClientGamePacketListener, FriendlyByteBuf> PROTOCOL =
            ProtocolInfoBuilder.clientboundProtocol(ConnectionProtocol.PLAY, builder -> builder
                    .addPacket(CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE, ClientboundKeepAlivePacket.STREAM_CODEC)
                    .addPacket(GamePacketTypes.CLIENTBOUND_START_CONFIGURATION,
                            ClientboundStartConfigurationPacket.STREAM_CODEC));

    /** A channel whose event loop takes no new tasks once it is stopped. */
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
                        switch (method.getName()) {
                            case "execute", "schedule" -> throw new RejectedExecutionException("stopped");
                            case "inEventLoop" -> {
                                return false;
                            }
                            default -> {
                                try {
                                    return method.invoke(loop, arguments);
                                } catch (InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            }
                        }
                    });
        }
    }

    /** Takes the packets in place of the client, ahead of vanilla's encoder. */
    private static final class Client extends ChannelOutboundHandlerAdapter {
        private final List<Packet<?>> received = new ArrayList<>();

        /** The socket is full, so nobody hears that a packet was written. */
        private boolean stalled;
        private @Nullable ChannelPromise waiting;

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            this.received.add((Packet<?>) message);
            if (this.stalled) {
                this.waiting = promise;
            } else {
                promise.trySuccess();
            }
        }

        private List<Long> pings() {
            List<Long> pings = new ArrayList<>();
            for (Packet<?> packet : this.received) {
                if (packet instanceof ClientboundKeepAlivePacket ping) {
                    pings.add(ping.getId());
                }
            }
            return pings;
        }

        private long disconnects() {
            return this.received.stream().filter(ClientboundDisconnectPacket.class::isInstance).count();
        }
    }

    private final PlayConnection connection = new PlayConnection();
    private final StoppableChannel channel = new StoppableChannel(this.connection);
    private final Client client = new Client();

    private long nowMillis;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void stopTheClock() {
        this.channel.freezeTime();
        this.channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, "client", this.client);
    }

    @AfterEach
    void close() {
        this.channel.stopped = false;
        this.channel.finishAndReleaseAll();
    }

    private PlayLiveness start(int measuredBefore) {
        PlayLiveness liveness = new PlayLiveness(this.connection, this.channel, measuredBefore,
                () -> TimeUnit.MILLISECONDS.toNanos(this.nowMillis));
        liveness.start();
        this.channel.runPendingTasks();
        return liveness;
    }

    /** The time passes, and the event loop runs the timers at its end. */
    private void pass(long millis) {
        this.nowMillis += millis;
        this.channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
        this.channel.runPendingTasks();
    }

    private long lastPing() {
        return this.client.pings().getLast();
    }

    private void checkTimedOut() {
        this.channel.runPendingTasks();
        assertFalse(this.channel.isOpen());
        DisconnectionDetails details = this.connection.getDisconnectionDetails();
        assertNotNull(details);
        assertEquals(Component.translatable("disconnect.timeout"), details.reason());
    }

    @Test
    void pingsOncePerInterval() {
        PlayLiveness liveness = this.start(0);
        this.pass(INTERVAL - 1);
        assertEquals(List.of(), this.client.pings());
        this.pass(1);
        assertEquals(1, this.client.pings().size());

        // The next one is due an interval after the last, not after its answer.
        this.pass(INTERVAL - 1);
        liveness.answer(this.lastPing());
        assertEquals(1, this.client.pings().size());
        this.pass(1);
        assertEquals(2, this.client.pings().size());
        assertNotEquals(this.client.pings().getFirst(), this.lastPing());
    }

    @Test
    void averagesTheLatencyLikeVanilla() {
        PlayLiveness liveness = this.start(100);
        this.pass(INTERVAL);
        this.pass(400);
        liveness.answer(this.lastPing());
        assertEquals((100 * 3 + 400) / 4, liveness.latency());

        this.pass(INTERVAL - 400);
        this.pass(15);
        liveness.answer(this.lastPing());
        assertEquals((175 * 3 + 15) / 4, liveness.latency());
    }

    @Test
    void disconnectsASilentClientOnce() {
        PlayLiveness liveness = this.start(80);
        this.pass(INTERVAL);
        this.pass(INTERVAL - 1);
        assertEquals(0, this.client.disconnects());

        this.client.stalled = true;
        this.pass(1);
        assertEquals(1, this.client.disconnects());
        assertFalse(this.channel.config().isAutoRead());

        // The reason is still on its way. Neither an answer nor the time changes anything.
        liveness.answer(this.lastPing());
        this.pass(3 * INTERVAL);
        assertEquals(1, this.client.pings().size());
        assertEquals(1, this.client.disconnects());
        assertEquals(80, liveness.latency());
        assertTrue(this.channel.isOpen());
        assertEquals(NO_TIMER, this.channel.runScheduledPendingTasks());

        assertNotNull(this.client.waiting);
        this.client.waiting.setSuccess();
        this.channel.runPendingTasks();
        this.checkTimedOut();
    }

    @Test
    void disconnectsAfterAWrongAnswer() {
        PlayLiveness liveness = this.start(80);
        this.pass(INTERVAL);
        liveness.answer(this.lastPing() + 1);
        assertEquals(1, this.client.disconnects());
        assertEquals(80, liveness.latency());
        this.checkTimedOut();
    }

    @Test
    void disconnectsAfterASecondAnswer() {
        PlayLiveness liveness = this.start(0);
        this.pass(INTERVAL);
        liveness.answer(this.lastPing());
        assertEquals(0, liveness.latency());
        liveness.answer(this.lastPing());
        assertEquals(1, this.client.disconnects());
        this.checkTimedOut();
    }

    /** The timer runs before the event loop reads what came meanwhile. */
    @Test
    void readsTheSocketAfterTheEventLoopStoodStill() {
        PlayLiveness liveness = this.start(0);
        this.pass(INTERVAL);
        this.pass(3 * INTERVAL);
        assertEquals(0, this.client.disconnects());

        liveness.answer(this.lastPing());
        this.pass(INTERVAL);
        assertEquals(2, this.client.pings().size());
        assertEquals(0, this.client.disconnects());
    }

    @Test
    void disconnectsASilentClientAfterTheEventLoopStoodStill() {
        this.start(0);
        this.pass(INTERVAL);
        this.pass(3 * INTERVAL);
        assertEquals(0, this.client.disconnects());

        // Only once, however late the event loop is the next time.
        this.pass(3 * INTERVAL);
        assertEquals(1, this.client.disconnects());
        this.checkTimedOut();
    }

    /** Vanilla drops the answer once it waits for the end of the phase. */
    @Test
    void waitsForTheEndOfThePhaseInPlaceOfAnAnswer() {
        PlayLiveness liveness = this.start(0);
        this.pass(INTERVAL);
        this.pass(INTERVAL - 1);
        liveness.closeListener();
        this.pass(INTERVAL - 1);
        assertTrue(this.channel.isOpen());

        // Nothing can be written between two protocols.
        this.pass(1);
        assertEquals(1, this.client.received.size());
        this.checkTimedOut();
    }

    @Test
    void sendsNoPingAfterTheListenerIsClosed() {
        PlayLiveness liveness = this.start(0);
        this.pass(INTERVAL - 1);
        liveness.closeListener();
        this.pass(1);
        assertEquals(List.of(), this.client.received);
        assertTrue(this.channel.isOpen());

        // A second packet of the kind doesn't give the client more time.
        liveness.closeListener();
        this.pass(INTERVAL - 1);
        this.checkTimedOut();
    }

    /** The server thread sends the end of the phase after the timer has found the listener open. */
    @Test
    void aPingBehindTheEndOfThePhaseHarmsNobody() {
        this.channel.pipeline().remove(this.client);
        this.connection.setupOutboundProtocol(PROTOCOL.bind(FriendlyByteBuf::new));
        PlayLiveness liveness = this.start(0);
        List<Throwable> failures = new ArrayList<>();
        this.channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, "overtake",
                new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                        liveness.closeListener();
                        context.write(ClientboundStartConfigurationPacket.INSTANCE);
                        context.write(message, promise.addListener(result -> failures.add(result.cause())));
                    }
                });

        this.pass(INTERVAL);
        assertEquals(1, failures.size());
        assertNotNull(failures.getFirst(), "Vanilla's encoder took a packet of the phase before");
        this.channel.checkException();
        assertTrue(this.channel.isOpen());
        assertNull(this.connection.getDisconnectionDetails());

        this.pass(INTERVAL);
        this.checkTimedOut();
    }

    /** From the game to the configuration and back, on one connection. */
    @Test
    void aFormerPhaseDoesNothingToTheNext() {
        PlayLiveness former = this.start(0);
        this.pass(INTERVAL);
        long formerPing = this.lastPing();
        former.closeListener();
        former.end();
        this.channel.runPendingTasks();
        assertEquals(NO_TIMER, this.channel.runScheduledPendingTasks());

        PlayLiveness next = this.start(80);
        former.end();
        former.answer(formerPing);
        former.skip(Long.MAX_VALUE);
        this.pass(INTERVAL - 1);
        assertEquals(1, this.client.pings().size());
        assertTrue(this.channel.isOpen());

        this.pass(1);
        assertEquals(2, this.client.pings().size());
        next.answer(this.lastPing());
        assertEquals(60, next.latency());
        assertEquals(0, this.client.disconnects());
    }

    @Test
    void endsBeforeItBegins() {
        PlayLiveness liveness = new PlayLiveness(this.connection, this.channel, 0, () -> 0);
        liveness.start();
        liveness.end();
        this.channel.runPendingTasks();
        assertEquals(NO_TIMER, this.channel.runScheduledPendingTasks());
    }

    @Test
    void endsWithTheChannel() {
        PlayLiveness liveness = this.start(0);
        this.pass(INTERVAL);
        this.channel.close();
        this.channel.runPendingTasks();
        liveness.answer(this.lastPing() + 1);
        liveness.skip(Long.MAX_VALUE);
        this.pass(2 * INTERVAL);
        assertEquals(1, this.client.received.size());
        assertNull(this.connection.getDisconnectionDetails());

        // One that starts too late sets no timer either.
        this.start(0);
        assertEquals(NO_TIMER, this.channel.runScheduledPendingTasks());
    }

    @Test
    void endsQuietlyWithTheEventLoop() {
        PlayLiveness running = this.start(0);
        this.channel.stopped = true;
        running.end();

        PlayLiveness late = this.start(0);
        late.answer(1);
        late.end();
        assertEquals(List.of(), this.client.received);
        assertNull(this.connection.getDisconnectionDetails());
    }

    @Test
    void aTestSkipsNoFurtherThanToTheNextDeadline() {
        PlayLiveness liveness = this.start(0);
        liveness.skip(Long.MAX_VALUE);
        this.channel.runPendingTasks();
        assertEquals(1, this.client.pings().size());

        liveness.skip(TimeUnit.SECONDS.toNanos(4));
        this.channel.runPendingTasks();
        liveness.answer(this.lastPing());
        assertEquals(1000, liveness.latency());

        liveness.skip(Long.MAX_VALUE);
        this.channel.runPendingTasks();
        assertEquals(2, this.client.pings().size());
        liveness.skip(Long.MAX_VALUE);
        this.channel.runPendingTasks();
        this.checkTimedOut();
    }
}
