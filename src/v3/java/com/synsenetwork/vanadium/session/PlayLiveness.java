package com.synsenetwork.vanadium.session;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Pings the client of one play phase, measures its latency and ends the connection if it doesn't answer, with
 * vanilla's packets and times. Vanilla does this in the server's tick. Here the connection's event loop does, so a
 * server thread that stands still neither delays a ping nor costs a player the connection.
 *
 * <p>There is one timer at a time, and none once the phase or the connection has ended. Nothing here waits or touches
 * the game: the server thread finds the closed channel in its next tick and removes the player.
 *
 * <p>A client that takes nothing doesn't get the reason for the disconnect either. Such a connection is left to the
 * limits of the {@link PacketOutput} and to vanilla's read timeout.
 */
public final class PlayLiveness {
    /** From one ping to the next, and what the client has for its answer. */
    private static final long INTERVAL_NANOS =
            TimeUnit.MILLISECONDS.toNanos(ServerCommonPacketListenerImpl.LATENCY_CHECK_INTERVAL);

    /** What the client has to leave the play phase. Vanilla's, which is private there. */
    private static final long CLOSED_NANOS = TimeUnit.SECONDS.toNanos(15);

    /** A timer that is later than this shows that the event loop itself stood still. Chosen, not measured. */
    private static final long LATE_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final Connection connection;
    private final Channel channel;
    private final LongSupplier clock;
    private final ChannelFutureListener channelClosed = _ -> this.end();

    /** Whoever sets it decides how the phase ends: with a timeout or without. */
    private final AtomicBoolean ended = new AtomicBoolean();

    /** Nothing may follow the packet that ends the phase. {@link #closedNanos} is written before. */
    private volatile boolean closed;
    private volatile long closedNanos;

    /** What a test has skipped. Written by the event loop. */
    private volatile long skippedNanos;

    /** In milliseconds. The player list can read it on the server thread. */
    private volatile int latency;

    /** The rest is the event loop's. Null while no timer is set. */
    private @Nullable ScheduledFuture<?> timer;

    /** When the next ping is due, or the answer to the last one. */
    private long dueNanos;
    private long sentNanos;

    /** The last ping's number. */
    private long challenge;
    private boolean pending;

    /** The client got more time for its answer, as the event loop was late. */
    private boolean extended;

    /** Visible for tests, which have a clock of their own. */
    PlayLiveness(Connection connection, Channel channel, int latency, LongSupplier clock) {
        this.connection = connection;
        this.channel = channel;
        this.latency = latency;
        this.clock = clock;
    }

    /**
     * For a connection that enters the play phase. Any thread.
     *
     * @param channel the connection's own, which vanilla keeps private
     * @param latency what was measured before, in milliseconds
     */
    public static PlayLiveness start(Connection connection, Channel channel, int latency) {
        PlayLiveness liveness = new PlayLiveness(connection, channel, latency, System::nanoTime);
        liveness.start();
        return liveness;
    }

    void start() {
        try {
            this.channel.eventLoop().execute(this::begin);
        } catch (RejectedExecutionException _) {
            // The event loop is shut down, and the connection with it.
            this.ended.set(true);
        }
    }

    private void begin() {
        if (this.ended.get()) {
            return;
        }

        this.channel.closeFuture().addListener(this.channelClosed);
        this.dueNanos = this.now() + INTERVAL_NANOS;
        this.setTimer(INTERVAL_NANOS);
    }

    /**
     * Before the packet that ends the play phase is sent. There are no more pings, and the client has to confirm the
     * end in time. An answer that is still missing doesn't matter, as vanilla drops it from here on. Any thread.
     */
    public void closeListener() {
        if (!this.closed) {
            this.closedNanos = this.now();
            this.closed = true;
        }
    }

    /** The phase is over, or somebody else disconnects the client. Any thread. A second call does nothing. */
    public void end() {
        if (!this.ended.compareAndSet(false, true)) {
            return;
        }
        if (this.channel.eventLoop().inEventLoop()) {
            this.release();
            return;
        }

        try {
            this.channel.eventLoop().execute(this::release);
        } catch (RejectedExecutionException _) {
            // The event loop is shut down and runs no timer any more.
        }
    }

    /** The channel can outlive many phases, so it must not keep the listener of one. */
    private void release() {
        this.channel.closeFuture().removeListener(this.channelClosed);
        this.cancelTimer();
    }

    /** The client has answered a ping. Event loop. */
    public void answer(long id) {
        if (this.ended.get()) {
            return;
        }
        if (!this.pending || id != this.challenge) {
            this.timeOut();
            return;
        }

        this.pending = false;
        int measured = (int) TimeUnit.NANOSECONDS.toMillis(this.now() - this.sentNanos);
        // Vanilla's average.
        this.latency = (this.latency * 3 + measured) / 4;
    }

    /** The average round trip in milliseconds. Any thread. */
    public int latency() {
        return this.latency;
    }

    /**
     * Only for tests: moves this connection's clock on, no further than to its next deadline, and acts on that. Any
     * thread.
     */
    public void skip(long nanos) {
        this.channel.eventLoop().execute(() -> {
            if (this.ended.get()) {
                return;
            }

            long deadline = this.closed ? this.closedNanos + CLOSED_NANOS : this.dueNanos;
            long left = Math.max(0, deadline - this.now());
            this.skippedNanos = this.skippedNanos + Math.min(left, nanos);
            this.cancelTimer();
            this.check();
        });
    }

    private long now() {
        return this.clock.getAsLong() + this.skippedNanos;
    }

    private void setTimer(long delayNanos) {
        // The channel can have closed since the caller looked.
        if (!this.ended.get()) {
            this.timer = this.channel.eventLoop().schedule(this::check, delayNanos, TimeUnit.NANOSECONDS);
        }
    }

    private void cancelTimer() {
        if (this.timer != null) {
            this.timer.cancel(false);
            this.timer = null;
        }
    }

    private void check() {
        this.timer = null;
        if (this.ended.get()) {
            return;
        }

        // Read once, as another thread can close the listener meanwhile.
        boolean waitsForClient = this.closed;
        long deadline = waitsForClient ? this.closedNanos + CLOSED_NANOS : this.dueNanos;
        long lateNanos = this.now() - deadline;
        if (lateNanos < 0) {
            this.setTimer(-lateNanos);
            return;
        }
        if (!waitsForClient && !this.pending) {
            this.ping();
            return;
        }

        if (lateNanos >= LATE_NANOS && !this.extended) {
            // What the client sent can still be in the socket, which an event loop that stood still has not read.
            this.extended = true;
            this.setTimer(Math.min(lateNanos, INTERVAL_NANOS));
            return;
        }
        this.timeOut();
    }

    private void ping() {
        this.sentNanos = this.now();
        this.dueNanos = this.sentNanos + INTERVAL_NANOS;
        // Milliseconds as in vanilla: clients of older versions only have 32 bits for it.
        this.challenge = Math.max(this.challenge + 1, TimeUnit.NANOSECONDS.toMillis(this.sentNanos));
        this.pending = true;
        this.extended = false;
        this.setTimer(INTERVAL_NANOS);
        this.connection.send(new ClientboundKeepAlivePacket(this.challenge), this::noteWritten, true);
    }

    /**
     * Whatever was sent before a ping is written first. That can be the packet that ends the phase, if the server
     * thread has sent it since {@link #check}. Vanilla's encoder goes with it, so the ping fails, and nobody needs it.
     */
    private void noteWritten(ChannelFuture written) {
        if (!written.isSuccess() && !this.closed && !this.ended.get()) {
            // As for any packet of vanilla's that nobody listens for.
            this.channel.pipeline().fireExceptionCaught(written.cause());
        }
    }

    /** Vanilla's {@code disconnect} would wait here for the server thread. */
    private void timeOut() {
        if (!this.ended.compareAndSet(false, true)) {
            return;
        }

        this.release();
        // The reason comes first: the server thread reads it as soon as it finds the channel closed.
        DisconnectionDetails details = new DisconnectionDetails(Component.translatable("disconnect.timeout"));
        ((ConnectionAccess) this.connection).vanadium$setDisconnectionDetails(details);
        if (this.closed) {
            // Between two protocols there is no encoder for a reason.
            this.channel.close();
            return;
        }

        this.connection.send(new ClientboundDisconnectPacket(details.reason()), _ -> this.channel.close(), true);
        this.connection.setReadOnly();
    }
}
