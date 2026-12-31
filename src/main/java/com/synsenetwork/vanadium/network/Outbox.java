package com.synsenetwork.vanadium.network;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelPipeline;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.Packet;
import org.jctools.queues.MpscUnboundedArrayQueue;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What a play connection sends, in order. Any thread appends without waiting; {@link #flush} starts one event-loop task
 * that encodes everything queued into one buffer and writes it once, below the encoder, compressor and prepender.
 * Vanilla instead queues a task per packet, and its pipeline allocates about three buffers for each: with 100 players
 * among 1,300 entities (1,750 packets per player and tick) that took 190 of the server's 260 ms of CPU per tick.
 *
 * <p>A packet broadcast to several players is encoded once, on the sending thread ({@link SharedPacket}).
 *
 * <p>Some packets still take the pipeline, after everything queued before them: those with a listener and those
 * {@link FrameEncoder#encode} turns down. So does every packet when the pipeline has handlers this class does not know,
 * when the connection is in memory, and while batching is turned off.
 */
public final class Outbox implements Runnable {
    private static final int QUEUE_CHUNK = 128;
    private static final int MIN_BATCH = 1 << 10;
    private static final int MAX_BATCH = 1 << 18;

    private static final Set<String> KNOWN_HANDLERS = Set.of(HandlerNames.COMPRESS, HandlerNames.ENCODER,
            "fabric:splitter", HandlerNames.UNBUNDLER, "hackfix");

    private static final ThreadLocal<LastSent> LAST_SENT = ThreadLocal.withInitial(LastSent::new);

    /** A packet whose sender wants to know when it is written. */
    private record PacketWithListener(Packet<?> packet, ChannelFutureListener listener) {
    }

    /** Frames that somebody else encoded with {@code threshold}. */
    private record Frames(ByteBuf bytes, int threshold) {
    }

    /** A packet more than one connection gets, and its frames for connections with {@code threshold}. */
    private record SharedPacket(Packet<?> packet, int threshold, byte[] frames) {
    }

    /** The packet a thread sent last: sending it again means a broadcast. */
    private static final class LastSent {
        private @Nullable Packet<?> packet;
        private @Nullable SharedPacket shared;

        /** Whether {@link #packet} has turned out to need the pipeline, or to differ from receiver to receiver. */
        private boolean isUnshareable;
    }

    private final PacketContextProvider packetContext;
    private final Channel channel;
    private final ProtocolInfo<?> protocol;

    /** Of the compression, in bytes; -1 without one. */
    private final int threshold;

    /** Whether {@link FrameEncoder}'s frames are what the pipeline would have made. */
    private final boolean framed;

    /** {@link Packet}s, {@link SharedPacket}s, {@link PacketWithListener}s and {@link Frames}. */
    private final MpscUnboundedArrayQueue<Object> queue = new MpscUnboundedArrayQueue<>(QUEUE_CHUNK);
    private final AtomicBoolean scheduled = new AtomicBoolean();

    /** Only the event loop uses these. */
    private boolean draining;
    private boolean drainAgain;
    private @Nullable ByteBuf batch;
    private int batchCapacity = MIN_BATCH;

    /** A terminal packet was written: the encoder is gone, and what follows meets vanilla's error. */
    private boolean ended;

    public Outbox(Connection connection, Channel channel, ProtocolInfo<?> protocol) {
        this.packetContext = connection;
        this.channel = channel;
        this.protocol = protocol;
        this.threshold = channel.pipeline().get(HandlerNames.COMPRESS) instanceof CompressionEncoder compressor
                ? compressor.getThreshold() : -1;
        this.framed = knows(channel.pipeline());
        // Releases what is queued at that moment; sendFrames looks after what is added later.
        channel.closeFuture().addListener(_ -> this.drain());
    }

    /** Any thread. {@code listener} hears when the packet is written. */
    public void send(Packet<?> packet, @Nullable ChannelFutureListener listener) {
        if (listener != null) {
            this.queue.offer(new PacketWithListener(packet, listener));
            return;
        }
        if (!this.isBatching()) {
            this.queue.offer(packet);
            return;
        }

        LastSent last = LAST_SENT.get();
        if (last.packet != packet) {
            last.packet = packet;
            last.shared = null;
            last.isUnshareable = false;
            this.queue.offer(packet);
            return;
        }

        if (!last.isUnshareable && (last.shared == null || last.shared.threshold != this.threshold)) {
            last.shared = this.share(packet);
            last.isUnshareable = last.shared == null;
        }
        this.queue.offer(last.shared == null ? packet : last.shared);
    }

    /** Appends frames made with {@code threshold} ({@link FrameEncoder}); takes over the buffer. Any thread. */
    public void sendFrames(ByteBuf frames, int threshold) {
        this.queue.offer(new Frames(frames, threshold));
        if (!this.channel.isActive()) {
            this.flush();
        }
    }

    /** {@link #flush}, or once for everything a round of {@link PlayerInput} sends. */
    public void flushSoon() {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.playerInput().flushesLater(this)) {
            this.flush();
        }
    }

    /** Has everything sent so far written and flushed. Any thread. */
    public void flush() {
        if (this.channel.eventLoop().inEventLoop()) {
            this.drain();
        } else if (this.scheduled.compareAndSet(false, true)) {
            this.channel.eventLoop().execute(this);
        }
    }

    /** On the event loop. */
    @Override
    public void run() {
        // Cleared first: whoever appends after this schedules another run, so nothing is left behind.
        this.scheduled.set(false);
        this.drain();
    }

    private boolean isBatching() {
        return this.framed && Vanadium.config().enabled && Vanadium.config().batchPackets;
    }

    /** What {@link #send} queues for every receiver of a broadcast; null if they cannot share it. */
    private @Nullable SharedPacket share(Packet<?> packet) {
        ByteBuf out = this.channel.alloc().heapBuffer();
        try {
            FrameEncoder encoder = FrameEncoder.get();
            if (!encoder.forEverybody(() -> encoder.encode(packet, this.protocol, this.threshold, out))) {
                return null;
            }

            byte[] frames = new byte[out.readableBytes()];
            out.readBytes(frames);
            return new SharedPacket(packet, this.threshold, frames);
        } finally {
            out.release();
        }
    }

    private void drain() {
        // A failing write reports to the connection, which may send a disconnect.
        if (this.draining) {
            this.drainAgain = true;
            return;
        }

        this.draining = true;
        try {
            do {
                this.drainAgain = false;
                if (this.channel.isActive()) {
                    PacketContext.runWithContext(this.packetContext, this::writeQueued);
                } else {
                    this.releaseQueued();
                }
            } while (this.drainAgain);
        } finally {
            this.draining = false;
        }
    }

    private void writeQueued() {
        for (Object message = this.queue.poll(); message != null; message = this.queue.poll()) {
            // After a terminal packet everything meets the pipeline, which has no protocol to encode with.
            boolean batching = this.isBatching() && !this.ended;
            switch (message) {
                case PacketWithListener listened -> this.writeThrough(listened.packet, listened.listener);
                case Frames frames when batching && frames.threshold == this.threshold -> {
                    this.writeBatch();
                    this.writeFrames(frames.bytes);
                }
                case Frames frames -> this.writeUnframed(frames);
                case SharedPacket shared when batching -> this.batch().writeBytes(shared.frames);
                case SharedPacket shared -> this.writeThrough(shared.packet, null);
                default -> {
                    Packet<?> packet = (Packet<?>) message;
                    if (!batching || !FrameEncoder.get().encode(packet, this.protocol, this.threshold, this.batch())) {
                        this.writeThrough(packet, null);
                    }
                }
            }

            if (this.batch != null && this.batch.readableBytes() >= MAX_BATCH) {
                this.writeBatch();
            }
        }
        this.writeBatch();
        this.channel.flush();
    }

    private void writeThrough(Packet<?> packet, @Nullable ChannelFutureListener listener) {
        this.writeBatch();
        if (listener == null) {
            this.channel.write(packet, this.channel.voidPromise());
        } else {
            this.channel.write(packet).addListener(listener);
        }
        if (packet.isTerminal()) {
            this.ended = true;
        }
    }

    /** Frames that do not fit this connection become packets again, for the rest of the pipeline. */
    private void writeUnframed(Frames frames) {
        this.writeBatch();
        try {
            ChannelHandlerContext encoder = this.channel.pipeline().context(HandlerNames.ENCODER);
            if (encoder != null) {
                FrameEncoder.get().unframe(frames.bytes, frames.threshold,
                        body -> encoder.write(body, encoder.voidPromise()));
            }
        } finally {
            frames.bytes.release();
        }
    }

    /** The frames that are written together, for more of them. */
    private ByteBuf batch() {
        if (this.batch == null) {
            this.batch = this.channel.alloc().ioBuffer(this.batchCapacity);
        }
        return this.batch;
    }

    private void writeBatch() {
        ByteBuf written = this.batch;
        if (written == null) {
            return;
        }

        this.batch = null;
        // Fits the last batch, so steady traffic never grows a buffer.
        this.batchCapacity = Math.clamp(written.readableBytes() + written.readableBytes() / 4, MIN_BATCH, MAX_BATCH);
        if (written.isReadable()) {
            this.writeFrames(written);
        } else {
            written.release();
        }
    }

    /** Enters the pipeline where it skips the handlers whose work the frames already contain, but not encryption. */
    private void writeFrames(ByteBuf frames) {
        ChannelHandlerContext prepender = this.channel.pipeline().context(HandlerNames.PREPENDER);
        prepender.write(frames, prepender.voidPromise());
    }

    private void releaseQueued() {
        for (Object message = this.queue.poll(); message != null; message = this.queue.poll()) {
            if (message instanceof Frames frames) {
                frames.bytes.release();
            }
        }
    }

    /**
     * Whether the pipeline above the prepender is the one Minecraft and Fabric build, whose work batches already
     * contain. Any other outbound handler there wants to see each packet.
     */
    private static boolean knows(ChannelPipeline pipeline) {
        if (!(pipeline.get(HandlerNames.PREPENDER) instanceof Varint21LengthFieldPrepender)) {
            return false;
        }

        boolean above = false;
        for (Map.Entry<String, ChannelHandler> entry : pipeline) {
            String name = entry.getKey();
            if (name.equals(HandlerNames.PREPENDER)) {
                above = true;
                continue;
            }
            if (!above || !(entry.getValue() instanceof ChannelOutboundHandler handler)) {
                continue;
            }
            if (!KNOWN_HANDLERS.contains(name)
                    || name.equals(HandlerNames.COMPRESS) && !(handler instanceof CompressionEncoder)) {
                return false;
            }
        }
        return true;
    }
}
