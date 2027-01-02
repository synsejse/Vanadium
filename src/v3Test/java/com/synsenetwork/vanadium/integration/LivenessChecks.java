package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import com.synsenetwork.vanadium.session.LivenessAccess;
import com.synsenetwork.vanadium.session.PlayLiveness;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A client on TCP is pinged, measured and disconnected while the server thread stands still: each of these steps holds
 * it until the event loop is done. The clock of the connection skips the 15 s between two pings.
 */
final class LivenessChecks {
    private static final String NAME = "Pinged";
    private static final String TAP = "vanadium_liveness_tap";

    /** Further than any deadline, where the clock stops. */
    private static final long TO_DEADLINE = Long.MAX_VALUE;

    /** How long the clock says that an answer was on its way. Short of the deadline for it. */
    private static final Duration TRIP = Duration.ofSeconds(4);

    /** For one answer or the end of a connection, while the server thread stands still. */
    private static final Duration HOLD_LIMIT = Duration.ofSeconds(5);
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** What becomes of the client's answers. */
    private enum Answers {
        ARRIVE,
        /** They take {@link #TRIP}. */
        TAKE_TIME,
        GET_LOST,
        ARRIVE_TWICE
    }

    /** Between vanilla's decoder and its listener. Its methods run on the event loop. */
    private static final class Tap extends ChannelDuplexHandler {
        private final ServerCommonPacketListenerImpl listener;
        private final PlayLiveness liveness;

        /** Their numbers, in their order. */
        private final BlockingQueue<Long> pings = new LinkedBlockingQueue<>();

        /** What the game has as the latency after each answer, in milliseconds. */
        private final BlockingQueue<Integer> latencies = new LinkedBlockingQueue<>();
        private final AtomicInteger disconnects = new AtomicInteger();

        /** Set by the server thread. */
        private volatile Answers answers = Answers.ARRIVE;

        private Tap(ServerCommonPacketListenerImpl listener, PlayLiveness liveness) {
            this.listener = listener;
            this.liveness = liveness;
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            if (message instanceof ClientboundKeepAlivePacket ping) {
                this.pings.add(ping.getId());
            } else if (message instanceof ClientboundDisconnectPacket) {
                this.disconnects.incrementAndGet();
            }
            context.write(message, promise);
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            if (!(message instanceof ServerboundKeepAlivePacket)) {
                context.fireChannelRead(message);
                return;
            }

            switch (this.answers) {
                case ARRIVE -> this.deliver(context, message);
                case TAKE_TIME -> {
                    // The clock moves on in a task of the event loop, and the answer comes in the one after it.
                    this.liveness.skip(TRIP.toNanos());
                    context.channel().eventLoop().execute(() -> this.deliver(context, message));
                }
                case GET_LOST -> { }
                case ARRIVE_TWICE -> {
                    this.deliver(context, message);
                    this.deliver(context, message);
                }
            }
        }

        private void deliver(ChannelHandlerContext context, Object answer) {
            context.fireChannelRead(answer);
            this.latencies.add(this.listener.latency());
        }
    }

    private final MinecraftServer server;
    private TestClient client;

    /** These belong to the connection of the last {@link #tap}. */
    private Channel channel;
    private PlayLiveness liveness;
    private Tap tap;

    LivenessChecks(MinecraftServer server) {
        this.server = server;
    }

    void schedule(TickedChecks checks) {
        this.scheduleLogin(checks, "connect a player");
        checks.then("liveness: the latency is measured while the server thread stands still", this::measure);
        checks.then("liveness: a silent client is disconnected while the server thread stands still", () -> {
            this.tap.answers = Answers.GET_LOST;
            this.liveness.skip(TO_DEADLINE);
            this.awaitWhileHeld(this.tap.pings, "ping");
            this.liveness.skip(TO_DEADLINE);
            this.checkDisconnectedWhileHeld();
        });
        this.scheduleLogout(checks, "the silent player has left");

        this.scheduleLogin(checks, "connect the player again");
        checks.then("liveness: a second answer to a ping ends the connection", () -> {
            this.tap.answers = Answers.ARRIVE_TWICE;
            this.liveness.skip(TO_DEADLINE);
            this.checkDisconnectedWhileHeld();
            check(this.tap.pings.size() == 1, "the client was not pinged once: " + this.tap.pings);
        });
        this.scheduleLogout(checks, "the player with two answers has left");
    }

    private void scheduleLogin(TickedChecks checks, String label) {
        checks.then("liveness: " + label, () ->
                this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("liveness: " + label + " until it may act", LIMIT, () -> {
            this.client.view().checkConnected();
            return this.client.view().status() == ClientView.Status.READY;
        });
        checks.then("liveness: " + label + " with pings of its own", this::tap);
    }

    /** The server thread finds the closed channel in a tick, and says why it was closed. */
    private void scheduleLogout(TickedChecks checks, String label) {
        checks.await("liveness: " + label, LIMIT, () ->
                this.player() == null && this.client.view().failure() != null);
        checks.then("liveness: " + label + " and knows why", () -> {
            IOException failure = Objects.requireNonNull(this.client.view().failure());
            String reason = Component.translatable("disconnect.timeout").getString();
            check(failure.getMessage().contains(reason), "the client was told something else: " + failure);
            check(this.tap.disconnects.get() == 1, "the client was disconnected " + this.tap.disconnects + " times");
            this.client.close();
        });
    }

    private @Nullable ServerPlayer player() {
        return this.server.getPlayerList().getPlayerByName(NAME);
    }

    private void tap() {
        ServerPlayer player = Objects.requireNonNull(this.player(), NAME);
        PlayLiveness former = this.liveness;
        this.liveness = Objects.requireNonNull(((LivenessAccess) player.connection).vanadium$liveness(),
                "vanilla pings the player");
        check(this.liveness != former, "the connection got the pings of the one before");
        if (former != null) {
            // What is left of the player's former connection has no effect on this one.
            former.skip(TO_DEADLINE);
        }

        Connection connection = Reflection.get(
                Reflection.field(ServerCommonPacketListenerImpl.class, "connection"), player.connection);
        this.channel = ((ConnectionChannelAccessor) connection).vanadium$channel();
        Tap tap = new Tap(player.connection, this.liveness);
        this.tap = tap;
        // Ahead of every skip, which is a task of the same event loop.
        this.channel.eventLoop().execute(() ->
                this.channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, TAP, tap));
    }

    private void measure() {
        int before = Objects.requireNonNull(this.player()).connection.latency();
        this.tap.answers = Answers.TAKE_TIME;
        this.liveness.skip(TO_DEADLINE);
        int measured = this.awaitWhileHeld(this.tap.latencies, "answer");

        // Vanilla's average, of the time that was skipped and the little that really passed.
        long tripMillis = TRIP.toMillis();
        check(measured >= (before * 3 + tripMillis) / 4
                        && measured <= (before * 3 + tripMillis + HOLD_LIMIT.toMillis()) / 4,
                "a latency of " + before + " ms became " + measured + " ms after an answer that took " + tripMillis
                        + " ms");
        check(Objects.requireNonNull(this.player()).connection.latency() == measured,
                "the game has another latency");

        this.tap.answers = Answers.ARRIVE;
        this.liveness.skip(TO_DEADLINE);
        this.awaitWhileHeld(this.tap.latencies, "second answer");
        long first = this.awaitWhileHeld(this.tap.pings, "ping");
        long second = this.awaitWhileHeld(this.tap.pings, "second ping");
        check(first != second, "two pings had the same number");
        check(this.tap.pings.isEmpty(), "the client was pinged more than twice");
    }

    /** On the server thread, which does nothing else meanwhile. */
    private <T> T awaitWhileHeld(BlockingQueue<T> events, String what) {
        try {
            T event = events.poll(HOLD_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
            check(event != null, "no " + what + " while the server thread stood still");
            return event;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("the server thread was interrupted", e);
        }
    }

    private void checkDisconnectedWhileHeld() {
        check(this.channel.closeFuture().awaitUninterruptibly(HOLD_LIMIT.toNanos(), TimeUnit.NANOSECONDS),
                "the connection was not closed while the server thread stood still");
        check(this.player() != null, "the player was removed on another thread");
    }
}
