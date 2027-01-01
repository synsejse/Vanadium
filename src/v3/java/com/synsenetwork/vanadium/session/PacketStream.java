package com.synsenetwork.vanadium.session;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelOutboundBuffer;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.world.level.chunk.DataLayer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.nio.channels.ClosedChannelException;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The one order of everything that a connection in the play phase sends: vanilla's packets, its flushes, and the turns
 * of the connection's {@link PacketOutput}. Any thread appends without waiting, and the event loop writes. Vanilla
 * gives the event loop a task for every packet. Here one task writes all that was sent before a flush.
 *
 * <p>Packets that many clients get are encoded once ({@link SharedPacket#ofSent}), and their frames and those of the
 * output share the buffers of one {@link FrameBatch}. All others take vanilla's pipeline in their place of the order.
 *
 * <p>Like vanilla's, packets don't wait for a client that is full. Only the output does. A connection that is behind by
 * more than {@link #LIMIT_BYTES} is closed: no packet may be missing between two that the client gets. From then on
 * the stream takes nothing, and everybody who waits for a packet hears that it was not written.
 *
 * <p>A listener can wait for the channel to close, which the event loop has to do. So listeners hear of everything
 * there, and elsewhere only once the event loop is shut down. {@link #execute} is the way in for turn workers: also
 * when it refuses a task it runs no listener, logs nothing and leaves closing the connection to others.
 */
public final class PacketStream implements Runnable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Frames after which other connections of the event loop get their turn. Chosen, not measured. */
    static final int TURN_FRAMES = 512;

    /** What a packet for vanilla's pipeline counts as, in frames: it can be a chunk. Chosen, not measured. */
    private static final int PIPELINE_FRAMES = 32;

    /**
     * What may wait in this stream and in the channel, flushed or not. Chosen, not measured: room for the 640 chunks
     * that vanilla sends before it waits for the client, at 200 KiB each, or for 8 s of three broadcasts a tick from
     * each of 2,000 mobs while the event loop stands still.
     */
    private static final long LIMIT_BYTES = 128L << 20;

    /** This part of the limit is not worth a look at the channel. */
    private static final int SLACK_DIVISOR = 128;

    /** What is charged for a frequent broadcast or a task, its place in the queue included. */
    private static final int SMALL_BYTES = 128;

    /** What is charged for another packet whose size nobody knows before it is encoded. Chosen, not measured. */
    private static final int PACKET_BYTES = 512;

    /** The same for a mod's payload, and for the heightmaps and block entities of a chunk. */
    private static final int PAYLOAD_BYTES = 8 << 10;

    /** Ends a drain that writes only what was there when it began. */
    private static final Object MARK = new Object();

    /** A packet that is charged for more than {@link #PACKET_BYTES}. */
    private record LargePacket(Packet<?> packet, long bytes) {
    }

    /** A packet whose sender wants to know what became of it, and hears it once. */
    private static final class Listened implements ChannelFutureListener {
        private final Packet<?> packet;
        private final ChannelFutureListener listener;
        private final long bytes;
        private final AtomicBoolean told = new AtomicBoolean();

        private Listened(Packet<?> packet, ChannelFutureListener listener, long bytes) {
            this.packet = packet;
            this.listener = listener;
            this.bytes = bytes;
        }

        @Override
        public void operationComplete(ChannelFuture future) throws Exception {
            if (this.told.compareAndSet(false, true)) {
                this.listener.operationComplete(future);
            }
        }
    }

    /**
     * The listener of a packet that was refused. It is not charged: nobody may drop it, and the packet is gone.
     */
    private record Refused(ChannelFutureListener listener) {
    }

    /** A task that is either run or given back to its sender. */
    private static final class Task {
        private final Runnable body;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Task(Runnable body) {
            this.body = body;
        }

        private boolean claim() {
            return this.claimed.compareAndSet(false, true);
        }
    }

    private final ConnectionAccess access;
    private final Channel channel;
    private final long limitBytes;
    private final long slackBytes;

    /** Whether the frames are what vanilla's pipeline would make of a packet. */
    private final boolean isFramed;

    /**
     * {@link Packet}s, {@link LargePacket}s, {@link SharedPacket}s, {@link Listened}s, {@link Refused}s,
     * {@link Task}s and {@link #MARK}.
     */
    private final Queue<Object> queue = new ConcurrentLinkedQueue<>();

    /** What is charged for the queue. An entry counts from before it is there until the turn that takes it is over. */
    private final AtomicLong queuedBytes = new AtomicLong();

    /** A task of the event loop is queued for what was sent. */
    private final AtomicBoolean scheduled = new AtomicBoolean();

    /** The next turn flushes what it writes. Not in the queue, so there is always room for it. */
    private volatile boolean flushRequested;

    /** The stream takes nothing any more, and the channel is closed or about to be. */
    private final AtomicBoolean closing = new AtomicBoolean();

    /** A task found the connection too far behind. The stream takes nothing more, and the event loop closes it. */
    private volatile boolean behind;

    /** The play phase is over. What still comes doesn't wait for a flush. */
    private volatile boolean ended;

    /** Only the event loop uses these. Null once nothing can be framed any more, or if {@link #isFramed} is false. */
    private @Nullable FrameBatch frames;
    private boolean draining;

    /** A turn for what the last one left is queued. Only the event loop uses these, too. */
    private boolean continuing;
    private final Runnable continuation = this::continueTurn;

    /** Charged for entries that the event loop has taken and not released yet. */
    private long drainedBytes;

    /**
     * The stream of a connection that has just entered the play phase.
     *
     * @param channel the connection's own, which vanilla keeps private
     */
    public PacketStream(Connection connection, Channel channel) {
        this(connection, channel, LIMIT_BYTES);
    }

    /** Visible for tests, whose connections fall behind sooner. */
    PacketStream(Connection connection, Channel channel, long limitBytes) {
        if (channel.isOpen() && channel.pipeline().context(connection) == null) {
            throw new IllegalArgumentException("The channel belongs to another connection");
        }

        this.access = (ConnectionAccess) connection;
        this.channel = channel;
        this.limitBytes = limitBytes;
        this.slackBytes = limitBytes / SLACK_DIVISOR;
        ProtocolInfo<?> protocol = ((MotionOutputAccess) connection).vanadium$outboundProtocol();
        this.frames = protocol != null && FrameBatch.fits(channel.pipeline())
                ? new FrameBatch(channel, protocol) : null;
        this.isFramed = this.frames != null;
        if (!this.isFramed && channel.isOpen()) {
            LOGGER.warn("Using Minecraft's packet encoder for a connection whose protocol or outgoing handlers "
                    + "do not support shared frames");
        }

        // Who waits for a packet that nobody flushed hears of the end, too.
        channel.closeFuture().addListener(_ -> this.schedule());
    }

    /**
     * Gives a packet its place. Without {@code flush} it is written with the next flush or task at the latest, as the
     * client can't get it earlier. Any thread but the event loop, where vanilla writes at once
     * ({@link #beforeDirect}).
     *
     * @param listener hears once when the packet is written, or that it can't be. On the event loop, unless that is
     *                 shut down: then on the thread that finds this out, where the channel is closed already
     */
    public void send(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush) {
        if (listener != null) {
            Listened listened = new Listened(packet, listener, retainedBytes(packet));
            if (!this.add(listened, listened.bytes)) {
                this.queue.add(new Refused(listener));
                this.schedule();
                return;
            }
        } else if (!this.addUnheard(packet)) {
            return;
        }

        if (flush) {
            this.flush();
        } else if (this.ended || !this.isOpen()) {
            this.schedule();
        }
    }

    private boolean addUnheard(Packet<?> packet) {
        SharedPacket<?> shared = this.isFramed ? SharedPacket.ofSent(packet) : null;
        if (shared != null) {
            return this.add(shared, SMALL_BYTES);
        }

        long bytes = retainedBytes(packet);
        return this.add(bytes == PACKET_BYTES ? packet : new LargePacket(packet, bytes), bytes);
    }

    /** About what a packet keeps in memory. Only chunks and light are known to be large before they are encoded. */
    private static long retainedBytes(Packet<?> packet) {
        return switch (packet) {
            case ClientboundLevelChunkWithLightPacket chunk -> PAYLOAD_BYTES
                    + chunk.chunkData().getReadBuffer().readableBytes() + lightBytes(chunk.lightData());
            case ClientboundLightUpdatePacket light -> PACKET_BYTES + lightBytes(light.lightData());
            case ClientboundCustomPayloadPacket _ -> PAYLOAD_BYTES;
            case BundlePacket<?> bundle -> {
                long bytes = PACKET_BYTES;
                for (Packet<?> part : bundle.subPackets()) {
                    bytes += retainedBytes(part);
                }
                yield bytes;
            }
            default -> PACKET_BYTES;
        };
    }

    private static long lightBytes(ClientboundLightUpdatePacketData light) {
        return (long) (light.skyUpdates().size() + light.blockUpdates().size()) * DataLayer.SIZE;
    }

    /** Takes an entry, or closes the connection if that is too far behind. False if the entry is not in the queue. */
    private boolean add(Object entry, long bytes) {
        if (!this.charge(bytes)) {
            this.closeBehind();
            return false;
        }

        this.queue.add(entry);
        return true;
    }

    /** False, with nothing charged, if the stream takes nothing any more or the connection is too far behind. */
    private boolean charge(long bytes) {
        if (this.closing.get() || this.behind) {
            return false;
        }

        long queued = this.queuedBytes.addAndGet(bytes);
        // The event loop itself checks what it writes, so the channel only matters to a queue that grows.
        if (queued > this.slackBytes && queued + this.writtenBytes() > this.limitBytes) {
            this.queuedBytes.addAndGet(-bytes);
            return false;
        }
        return true;
    }

    private static long chargedBytes(Object entry) {
        return switch (entry) {
            case SharedPacket<?> _, Task _ -> SMALL_BYTES;
            case Listened listened -> listened.bytes;
            case LargePacket large -> large.bytes;
            case Packet<?> _ -> PACKET_BYTES;
            default -> 0;
        };
    }

    /** Tells a listener that its packet is not written. The event loop, or any thread once that is shut down. */
    private void fail(ChannelFutureListener listener) {
        // What a listener sends in place of its packet comes too late for the client.
        this.closeRefusing();
        try {
            listener.operationComplete(this.channel.newFailedFuture(new ClosedChannelException()));
        } catch (Throwable t) {
            // As in Netty, a listener that fails takes nothing with it.
            LOGGER.warn("A listener failed for a packet that was not sent", t);
        }
    }

    /** Has everything sent so far written and flushed. Any thread. */
    public void flush() {
        // After the packets and before the wake: a turn clears it before it looks at the queue.
        this.flushRequested = true;
        this.schedule();
    }

    /**
     * Runs a task on the event loop once, behind what was sent before and ahead of what is sent later. Any thread,
     * turn workers included.
     *
     * @throws RejectedExecutionException if it will never run, because the event loop is shut down or the connection is
     *                                    closed for being behind. A task that was taken earlier still runs
     */
    public void execute(Runnable task) {
        if (!this.charge(SMALL_BYTES)) {
            // Closing takes vanilla's code, which is not for a turn worker.
            this.behind = true;
            this.channel.eventLoop().execute(this);
            throw new RejectedExecutionException("The connection takes nothing any more");
        }

        Task entry = new Task(task);
        this.queue.add(entry);
        try {
            // A turn of its own. One that another thread is about to queue could still be rejected.
            this.channel.eventLoop().execute(this);
        } catch (RejectedExecutionException e) {
            // Who waits for a packet hears of this from the next flush, at the latest the one of vanilla's tick.
            if (entry.claim()) {
                throw e;
            }
        }
    }

    /** Whether packets can still reach the client. Any thread. */
    boolean isOpen() {
        return !this.closing.get() && !this.behind && this.channel.isOpen();
    }

    /** What the connection is charged for, in the stream and in the channel. Any thread. */
    long pendingBytes() {
        return this.queuedBytes.get() + this.writtenBytes();
    }

    private long writtenBytes() {
        ChannelOutboundBuffer written = this.channel.unsafe().outboundBuffer();
        return written == null ? 0 : written.totalPendingWriteBytes();
    }

    /**
     * Writes everything that is in the stream, before vanilla replaces the encoder. The connection sends past the
     * stream from here on. What other threads still add goes to vanilla's pipeline as it is then. The server thread.
     */
    public void end() {
        this.ended = true;
        try {
            this.channel.eventLoop().execute(this::finish);
        } catch (RejectedExecutionException _) {
            this.abandon();
        }
    }

    private void finish() {
        this.drainSent();
        this.frames = null;
    }

    private void schedule() {
        if (!this.scheduled.compareAndSet(false, true)) {
            return;
        }

        try {
            this.channel.eventLoop().execute(this);
        } catch (RejectedExecutionException _) {
            this.abandon();
        }
    }

    private void closeBehind() {
        if (this.closing.get()) {
            return;
        }

        this.close(String.format(Locale.ROOT, "More than %.1f MiB waited to be sent to the client",
                this.limitBytes / (double) (1 << 20)));
    }

    /** Takes nothing more and closes the channel, without waiting for that. Any thread. */
    private void close(String reason) {
        if (!this.closing.compareAndSet(false, true) || !this.channel.isOpen()) {
            return;
        }

        // The reason comes first: the server thread reads it as soon as it finds the channel closed.
        this.access.vanadium$setDisconnectionDetails(new DisconnectionDetails(Component.literal(reason)));
        this.channel.close();
    }

    /** On the event loop, where another thread's {@link #close} can still be on its way. Any thread. */
    private void closeRefusing() {
        if (this.closing.get() && this.channel.isOpen() && this.channel.eventLoop().inEventLoop()) {
            this.channel.close();
        }
    }

    /**
     * For the thread that finds the event loop shut down: tells everybody who waits for a packet. A task stays until
     * its sender takes it back, as the event loop can still have a turn for it. Never a turn worker.
     */
    private void abandon() {
        // Before the queue: whoever adds something from here on finds the event loop shut down themselves.
        this.scheduled.set(false);
        this.close("The server's network threads are shut down");
        for (Object entry : this.queue) {
            // Only one of several threads in here, or of the event loop's last turn, gets an entry.
            if (entry == MARK || entry instanceof Task task && !task.claimed.get() || !this.queue.remove(entry)) {
                continue;
            }

            this.queuedBytes.addAndGet(-chargedBytes(entry));
            if (entry instanceof Listened listened) {
                this.fail(listened);
            } else if (entry instanceof Refused refused) {
                this.fail(refused.listener);
            }
        }
    }

    /** One turn on the event loop. */
    @Override
    public void run() {
        // Cleared first: whoever adds something from here on schedules another turn.
        this.scheduled.set(false);
        this.takeTurn();
    }

    private void continueTurn() {
        this.continuing = false;
        this.takeTurn();
    }

    private void takeTurn() {
        if (this.drain() || this.continuing) {
            return;
        }

        this.continuing = true;
        try {
            this.channel.eventLoop().execute(this.continuation);
        } catch (RejectedExecutionException _) {
            // The event loop runs its last tasks. Those of this stream are among them.
            this.continuing = false;
            this.abandon();
            this.drainSent();
        }
    }

    /** Writes what is in the stream when this is called, however fast other threads add to it. */
    private void drainSent() {
        this.queue.add(MARK);
        boolean done = false;
        while (!done) {
            done = this.drain();
        }
    }

    /** Writes for one turn. False if that left something in the queue, ahead of a {@link #MARK} if there is one. */
    private boolean drain() {
        if (this.behind) {
            this.closeBehind();
        }

        boolean flushes = this.flushRequested;
        if (flushes) {
            this.flushRequested = false;
        }

        this.draining = true;
        try {
            int written = 0;
            boolean done = false;
            Object next = null;
            while (!done && written < TURN_FRAMES) {
                next = this.queue.poll();
                if (next == null || next == MARK) {
                    done = true;
                } else {
                    written += this.write(next);
                }
            }

            // The flush can be for what is left, also behind a mark. Only an empty queue shows that it is not.
            if (flushes && next != null) {
                this.flushRequested = true;
            }
            this.writeFrames();
            if (flushes) {
                this.channel.flush();
            }
            this.limitWritten();
            return done;
        } finally {
            this.draining = false;
        }
    }

    /** Returns what that counts as, in frames. */
    private int write(Object next) {
        this.drainedBytes += chargedBytes(next);
        if (next instanceof Task task) {
            this.runTask(task);
            // A turn of the output has used up a share of its own.
            return TURN_FRAMES;
        }

        try {
            switch (next) {
                case SharedPacket<?> shared -> {
                    if (this.addFrame(shared)) {
                        return 1;
                    }
                    this.writeThrough(shared.packet(), null);
                }
                case Listened listened -> this.writeThrough(listened.packet, listened);
                case Refused refused -> this.fail(refused.listener);
                case LargePacket large -> this.writeThrough(large.packet, null);
                case Packet<?> packet -> this.writeThrough(packet, null);
                default -> throw new IllegalStateException("Nobody knows how to send " + next);
            }
        } catch (Throwable t) {
            // What follows would build on a packet that the client doesn't have.
            LOGGER.error("A packet could not be written", t);
            this.close("A packet could not be written: " + t);
            if (next instanceof Listened listened) {
                this.fail(listened);
            }
        }
        return PIPELINE_FRAMES;
    }

    /** As on the event loop itself, a task that fails takes nothing with it. */
    private void runTask(Task task) {
        if (!task.claim()) {
            return;
        }
        try {
            task.body.run();
        } catch (Throwable t) {
            LOGGER.error("A task of a connection failed", t);
        }
    }

    private void writeThrough(Packet<?> packet, @Nullable Listened listened) {
        if (this.isOpen()) {
            this.beforePipeline(packet);
            this.access.vanadium$writeSent(packet, listened);
            this.limitWritten();
        } else if (listened != null) {
            this.fail(listened);
        }
    }

    /** Releases what was taken from the queue, and closes a connection whose channel holds too much. */
    private void limitWritten() {
        if (this.drainedBytes != 0) {
            this.queuedBytes.addAndGet(-this.drainedBytes);
            this.drainedBytes = 0;
        }
        if (this.pendingBytes() <= this.limitBytes) {
            return;
        }

        // The socket may have room for what nobody has flushed yet.
        this.flushWritten();
        if (this.pendingBytes() > this.limitBytes) {
            this.closeBehind();
        }
    }

    /**
     * Adds a packet to the frames that are written together. False, with nothing added, if it has to take vanilla's
     * pipeline. The event loop, in a turn of this stream.
     */
    boolean addFrame(SharedPacket<?> packet) {
        return this.frames != null && this.isOpen() && this.frames.add(packet);
    }

    /** Hands the frames to the channel, ahead of a packet that takes vanilla's pipeline. The event loop. */
    void beforePipeline(Packet<?> packet) {
        this.writeFrames();
        if (packet.isTerminal()) {
            // Vanilla's encoder goes with it, and refuses what follows.
            this.frames = null;
        }
    }

    /**
     * Before vanilla writes a packet that the event loop itself sends. What was sent earlier goes first, unless this
     * is a consequence of writing it, such as the disconnect after a failure. The event loop.
     */
    public void beforeDirect(Packet<?> packet) {
        if (!this.draining) {
            this.drainSent();
        }
        // Vanilla asks nobody but the channel.
        this.closeRefusing();
        this.beforePipeline(packet);
    }

    /** Flushes what is written, without waiting for a place in the stream. The event loop. */
    void flushWritten() {
        this.writeFrames();
        this.channel.flush();
    }

    private void writeFrames() {
        if (this.frames != null) {
            this.frames.write();
        }
    }
}
