package com.synsenetwork.vanadium.session;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Writes to a vanilla {@link Connection} from its channel's event loop. Each packet goes through vanilla's
 * {@code doSendPacket}, and so through its encoder, compression and encryption. Only shared packets skip the first two
 * in a {@link FrameBatch}, which never outlives the turn that filled it. What vanilla sends itself meanwhile is a task
 * of the same event loop: it comes between two groups, never inside one.
 *
 * <p>Nothing here waits, as the event loop has other connections too. {@link Connection#send} takes the monitor of the
 * actions that wait for a connection, which the server thread can hold. In the play phase there are none left: they
 * only gather while the channel is not open, and the first packet of the login ran them. {@link Connection#disconnect}
 * waits until the channel is closed.
 */
public final class ConnectionTransport implements PacketTransport {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private final Connection connection;

    /** The same connection. */
    private final ConnectionAccess access;

    /** The same connection. */
    private final MotionOutputAccess frameAccess;

    private final Channel channel;

    /** Null if somebody else's handlers have to see each packet. Then shared packets are written like the others. */
    private final @Nullable FrameBatch batch;

    private @Nullable Writability writability;

    /** Hears from Netty when the socket has taken enough of what was written. */
    private static final class Writability extends ChannelInboundHandlerAdapter {
        private final Runnable ready;

        private Writability(Runnable ready) {
            this.ready = ready;
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext context) {
            if (context.channel().isWritable()) {
                this.ready.run();
            }
            context.fireChannelWritabilityChanged();
        }
    }

    private ConnectionTransport(Connection connection, Channel channel) {
        this.connection = connection;
        this.access = (ConnectionAccess) connection;
        this.frameAccess = (MotionOutputAccess) connection;
        this.channel = channel;
        ProtocolInfo<?> protocol = this.frameAccess.vanadium$outboundProtocol();
        this.batch = protocol != null && FrameBatch.fits(channel.pipeline())
                ? new FrameBatch(channel, protocol) : null;
        if (this.batch == null && channel.isOpen()) {
            LOGGER.warn("Using Minecraft's motion encoder for a connection whose protocol or outgoing handlers "
                    + "do not support shared frames");
        }
    }

    /**
     * The output of a connection in the play phase, until that ends. A connection has one at a time. Any thread.
     *
     * @param channel the connection's own, which vanilla keeps private
     */
    public static PacketOutput open(Connection connection, Channel channel, OutputLimits limits) {
        if (channel.isOpen() && channel.pipeline().context(connection) == null) {
            throw new IllegalArgumentException("The channel belongs to another connection");
        }
        return PacketOutput.open(new ConnectionTransport(connection, channel), limits);
    }

    @Override
    public void listen(Runnable ready) {
        this.writability = new Writability(ready);
        this.channel.pipeline().addLast(this.writability);
        this.channel.closeFuture().addListener(_ -> ready.run());
    }

    @Override
    public void execute(Runnable turn) {
        this.channel.eventLoop().execute(turn);
    }

    @Override
    public void schedule(Runnable task, long delayNanos) {
        this.channel.eventLoop().schedule(task, delayNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public long nanoTime() {
        return System.nanoTime();
    }

    @Override
    public boolean isOpen() {
        return this.channel.isOpen();
    }

    @Override
    public boolean isWritable() {
        return this.channel.isWritable();
    }

    @Override
    public void write(Packet<?> packet) {
        // A failed write can close the connection inside a group, and a closed one would keep the rest for later.
        if (this.connection.isConnected()) {
            this.writeBatch();
            this.access.vanadium$write(packet);
        }
    }

    @Override
    public void writeShared(SharedPacket<?> packet) {
        if (this.batch == null || !this.connection.isConnected() || !this.batch.add(packet)) {
            this.write(packet.packet());
            return;
        }
        this.frameAccess.vanadium$countFrame();
    }

    private void writeBatch() {
        if (this.batch != null) {
            this.batch.write();
        }
    }

    @Override
    public void flush() {
        if (this.connection.isConnected()) {
            this.writeBatch();
            this.connection.flushChannel();
        }
    }

    @Override
    public void disconnect(long stalledNanos) {
        if (!this.connection.isConnected()) {
            return;
        }

        // The reason comes first: the server thread reads it as soon as it finds the channel closed.
        this.access.vanadium$setDisconnectionDetails(new DisconnectionDetails(Component.literal(String.format(
                Locale.ROOT, "The client has not read what it was sent for %.1f s", stalledNanos / 1e9))));
        this.channel.close();
    }

    @Override
    public void detach() {
        // Left by a turn whose write failed or closed the connection.
        if (this.batch != null) {
            this.batch.release();
        }
        // A closed channel removes its handlers itself.
        if (this.writability != null && this.channel.pipeline().context(this.writability) != null) {
            this.channel.pipeline().remove(this.writability);
        }
    }
}
